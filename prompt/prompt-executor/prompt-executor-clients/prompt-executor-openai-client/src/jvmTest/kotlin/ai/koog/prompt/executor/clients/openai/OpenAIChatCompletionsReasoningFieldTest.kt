package ai.koog.prompt.executor.clients.openai

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.Prompt
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.streaming.StreamFrame
import ai.koog.prompt.streaming.toMessageResponse
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

/**
 * Some OpenAI-compatible providers name the Chat Completions reasoning field `reasoning` rather than
 * `reasoning_content`, in stream deltas and in assistant messages.
 */
class OpenAIChatCompletionsReasoningFieldTest {
    @Test
    fun testStreamedReasoningFieldPrecedesToolCall() = runTest {
        val frames = stream(
            delta("""{"role":"assistant"}"""),
            delta("""{"reasoning":"We"}"""),
            delta("""{"reasoning":" need 37 * 43 = 1591."}"""),
            delta(
                """{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"read_probe","arguments":"{\"name\": \"alpha\"}"}}]}"""
            ),
            delta("{}", finishReason = "tool_calls"),
            "[DONE]",
        )

        val arguments = """{"name": "alpha"}"""
        assertEquals(
            listOf(
                StreamFrame.ReasoningDelta(text = "We", index = 0),
                StreamFrame.ReasoningDelta(text = " need 37 * 43 = 1591.", index = 0),
                StreamFrame.ReasoningComplete(id = null, content = listOf("We need 37 * 43 = 1591."), index = 0),
                StreamFrame.ToolCallDelta("call_1", "read_probe", arguments, 0),
                StreamFrame.ToolCallComplete("call_1", "read_probe", arguments, 0),
            ),
            frames.dropLast(1),
        )
        assertEquals("tool_calls", assertIs<StreamFrame.End>(frames.last()).finishReason)

        val response = frames.toMessageResponse()
        assertEquals(2, response.parts.size, "Response should hold reasoning and the tool call: ${response.parts}")
        assertEquals(listOf("We need 37 * 43 = 1591."), assertIs<MessagePart.Reasoning>(response.parts[0]).content)
        val call = assertIs<MessagePart.Tool.Call>(response.parts[1])
        assertEquals("call_1", call.id)
        assertEquals("read_probe", call.tool)
        assertEquals("alpha", call.argsJson.getValue("name").jsonPrimitive.content)
    }

    @Test
    fun testStreamedReasoningFieldPrecedesText() = runTest {
        val frames = stream(
            delta("""{"role":"assistant"}"""),
            delta("""{"reasoning":"Add "}"""),
            delta("""{"reasoning":"the numbers."}"""),
            delta("""{"content":"1"}"""),
            delta("""{"content":"8"}"""),
            delta("{}", finishReason = "stop"),
            "[DONE]",
        )

        assertEquals(
            listOf(
                StreamFrame.ReasoningDelta(text = "Add ", index = 0),
                StreamFrame.ReasoningDelta(text = "the numbers.", index = 0),
                StreamFrame.TextDelta("1", 0),
                StreamFrame.TextDelta("8", 0),
            ),
            frames.filter { it is StreamFrame.ReasoningDelta || it is StreamFrame.TextDelta },
        )

        val response = frames.toMessageResponse()
        assertEquals(2, response.parts.size, "Response should hold reasoning and text: ${response.parts}")
        assertEquals(listOf("Add the numbers."), assertIs<MessagePart.Reasoning>(response.parts[0]).content)
        assertEquals("18", assertIs<MessagePart.Text>(response.parts[1]).text)
    }

    @Test
    fun testNonStreamingReasoningFieldBecomesReasoningPart() = runTest {
        val response = execute(completion(""""reasoning":"Add the numbers.","content":"18""""))

        assertEquals(
            listOf(listOf("Add the numbers.")),
            response.parts.filterIsInstance<MessagePart.Reasoning>().map { it.content },
        )
        assertEquals(listOf("18"), response.parts.filterIsInstance<MessagePart.Text>().map { it.text })
        assertEquals(2, response.parts.size, "Response should hold only reasoning and text: ${response.parts}")
    }

    @Test
    fun testReasoningContentWinsOverReasoningInEitherKeyOrder() = runTest {
        for (fields in listOf(
            """"reasoning_content":"Primary.","reasoning":"Alias."""",
            """"reasoning":"Alias.","reasoning_content":"Primary."""",
        )) {
            val frames = stream(delta("{$fields}"), delta("""{"content":"18"}"""), delta("{}", finishReason = "stop"))
            assertEquals(listOf("Primary."), frames.filterIsInstance<StreamFrame.ReasoningDelta>().map { it.text })

            for (message in listOf(""""role":"assistant",$fields,"content":"18"""", """$fields,"content":"18","role":"assistant"""")) {
                val response = execute(completion(message, role = null))
                assertEquals(
                    listOf(listOf("Primary.")),
                    response.parts.filterIsInstance<MessagePart.Reasoning>().map { it.content },
                    "Message $message",
                )
            }
        }
    }

    @Test
    fun testNullReasoningContentFallsBackToReasoning() = runTest {
        val frames = stream(delta("""{"reasoning_content":null,"reasoning":"Alias."}"""), delta("{}", finishReason = "stop"))
        assertEquals(listOf("Alias."), frames.filterIsInstance<StreamFrame.ReasoningDelta>().map { it.text })
    }

    @Test
    fun testNonStringReasoningIsIgnored() = runTest {
        for (value in listOf("""{"effort":"low","summary":"auto"}""", """[{"type":"text","text":"x"}]""", "true", "42", "null")) {
            val frames = stream(
                delta("""{"role":"assistant","reasoning":$value}"""),
                delta("""{"content":"18"}"""),
                delta("{}", finishReason = "stop"),
            )
            assertEquals(emptyList(), frames.filterIsInstance<StreamFrame.ReasoningDelta>(), "Stream value $value")
            assertEquals("18", frames.toMessageResponse().parts.filterIsInstance<MessagePart.Text>().single().text)

            val response = execute(completion(""""reasoning":$value,"content":"18""""))
            assertEquals(listOf("18"), response.parts.map { assertIs<MessagePart.Text>(it).text }, "Message value $value")
        }
    }

    @Test
    fun testReplayedReasoningIsSerialisedAsReasoningContent() = runTest {
        val transport = OpenAIResponsesParityTest.ScriptedResponsesTransport(
            postResponses = ArrayDeque(
                listOf(completion(""""reasoning":"Add the numbers.","content":"18""""), completion(""""content":"Done"""")),
            ),
        )
        val client = OpenAILLMClient(OpenAIClientSettings(), transport)
        val first = client.execute(Prompt.build("reasoning-field", OpenAIChatParams()) { user("Add 9 and 9") }, MODEL)

        val prompt = Prompt.build("reasoning-field", OpenAIChatParams()) {
            user("Add 9 and 9")
            message(first)
            user("Thanks")
        }
        client.execute(prompt, MODEL)

        val assistant = Json.parseToJsonElement(transport.requests[1]).jsonObject.getValue("messages").jsonArray
            .map { it.jsonObject }
            .single { it["role"]?.jsonPrimitive?.content == "assistant" }
        assertEquals(JsonPrimitive("Add the numbers."), assistant["reasoning_content"])
        assertFalse("reasoning" in assistant, "Request must not carry a reasoning field: $assistant")
    }

    private suspend fun stream(vararg events: String): List<StreamFrame> {
        val transport = OpenAIResponsesParityTest.ScriptedResponsesTransport(streamAttempts = ArrayDeque(listOf(events.toList())))
        return OpenAILLMClient(OpenAIClientSettings(), transport).executeStreaming(
            Prompt.build("reasoning-field", OpenAIChatParams()) { user("What is 37 * 43?") },
            MODEL,
            listOf(ToolDescriptor("read_probe", "Read a probe")),
        ).toList()
    }

    private suspend fun execute(body: String): Message.Assistant {
        val transport = OpenAIResponsesParityTest.ScriptedResponsesTransport(postResponses = ArrayDeque(listOf(body)))
        return OpenAILLMClient(OpenAIClientSettings(), transport)
            .execute(Prompt.build("reasoning-field", OpenAIChatParams()) { user("Add 9 and 9") }, MODEL)
    }

    private fun delta(delta: String, finishReason: String? = null): String {
        val finish = finishReason?.let { ""","finish_reason":"$it"""" }.orEmpty()
        return """{"id":"chatcmpl-probe","object":"chat.completion.chunk","created":1,"model":"probe-model","choices":[{"index":0,"delta":$delta$finish}]}"""
    }

    private fun completion(fields: String, role: String? = "assistant"): String {
        val message = role?.let { """{"role":"$it",$fields}""" } ?: "{$fields}"
        return """{"id":"chatcmpl-probe","object":"chat.completion","created":1,"model":"probe-model",
            "choices":[{"index":0,"message":$message,"finish_reason":"stop"}],
            "usage":{"prompt_tokens":5,"completion_tokens":5,"total_tokens":10}}"""
    }

    private companion object {
        val MODEL = OpenAIModels.Chat.GPT4o
    }
}
