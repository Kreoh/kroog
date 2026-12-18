package ai.koog.prompt.executor.clients.openai

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.Prompt
import ai.koog.prompt.streaming.StreamFrame
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class OpenAIResponsesReasoningStreamTest {
    @Test
    fun testReasoningPartsDecodeWhenAnswerOverlapsReasoningCompletion() = runTest {
        for (encrypted in listOf(null, "opaque-token")) {
            val frames = stream(
                reasoningStart + messageStart + textDelta("Blue ") + textDelta("kite") +
                    reasoningEnd(encrypted) + messageEnd("Blue kite") +
                    completed(reasoningItem(encrypted), messageItem("Blue kite"))
            )

            assertEquals(
                reasoningDeltas + listOf(
                    StreamFrame.TextDelta("Blue ", 1, MESSAGE_ID),
                    StreamFrame.TextDelta("kite", 1, MESSAGE_ID),
                    reasoningComplete(encrypted),
                    StreamFrame.TextComplete("Blue kite", 1, MESSAGE_ID),
                ),
                frames.dropLast(1),
            )
            assertUsage(frames.last())
        }
    }

    @Test
    fun testReasoningPartsDecodeWhenToolCallOverlapsReasoningCompletion() = runTest {
        val arguments = """{"colour":"blue"}"""
        val encodedArguments = JsonPrimitive(arguments).toString()
        fun call(status: String, arguments: String) =
            """{"id":"$CALL_ITEM_ID","type":"function_call","status":"$status","call_id":"call_kite","name":"find_kite","arguments":$arguments}"""

        val frames = stream(
            reasoningStart +
                """{"type":"response.output_item.added","output_index":1,"item":${call("in_progress", "\"\"")}}""" +
                """{"type":"response.function_call_arguments.delta","item_id":"$CALL_ITEM_ID","output_index":1,"delta":$encodedArguments}""" +
                reasoningEnd(encrypted = null) +
                """{"type":"response.function_call_arguments.done","item_id":"$CALL_ITEM_ID","output_index":1,"arguments":$encodedArguments}""" +
                """{"type":"response.output_item.done","output_index":1,"item":${call("completed", encodedArguments)}}""" +
                completed(reasoningItem(encrypted = null), call("completed", encodedArguments))
        )

        assertEquals(
            reasoningDeltas + listOf(
                StreamFrame.ToolCallDelta("call_kite", "find_kite", arguments, 1, CALL_ITEM_ID),
                reasoningComplete(encrypted = null),
                StreamFrame.ToolCallComplete("call_kite", "find_kite", arguments, 1, CALL_ITEM_ID),
            ),
            frames.dropLast(1),
        )
        assertUsage(frames.last())
    }

    @Test
    fun testReasoningTextWithoutSummaryIsStreamed() = runTest {
        val item = """{"id":"$REASONING_ID","type":"reasoning","status":"completed","summary":[],"content":[${reasoningPart("Check the wind.")}]}"""
        val frames = stream(
            listOf(
                reasoningAdded,
                contentPart("added", REASONING_ID, 0, reasoningPart("")),
                """{"type":"response.reasoning_text.delta","item_id":"$REASONING_ID","output_index":0,"content_index":0,"delta":"Check the wind."}""",
                """{"type":"response.reasoning_text.done","item_id":"$REASONING_ID","output_index":0,"content_index":0,"text":"Check the wind."}""",
                contentPart("done", REASONING_ID, 0, reasoningPart("Check the wind.")),
                """{"type":"response.output_item.done","output_index":0,"item":$item}""",
            ) + messageStart + textDelta("Windy") + messageEnd("Windy") + completed(item, messageItem("Windy"))
        )

        assertEquals(
            listOf(
                StreamFrame.ReasoningDelta(text = "Check the wind.", index = 0, providerItemId = REASONING_ID),
                StreamFrame.ReasoningComplete(
                    id = null,
                    content = listOf("Check the wind."),
                    summary = emptyList(),
                    index = 0,
                    providerItemId = REASONING_ID,
                ),
                StreamFrame.TextDelta("Windy", 1, MESSAGE_ID),
                StreamFrame.TextComplete("Windy", 1, MESSAGE_ID),
            ),
            frames.dropLast(1),
        )
        assertUsage(frames.last())
    }

    @Test
    fun testCompletionOnlyReasoningKeepsItsOutputIndex() = runTest {
        val item = """{"id":"$REASONING_ID","type":"reasoning","status":"completed","summary":[{"type":"summary_text","text":"Count the kites."}],"encrypted_content":"opaque-token"}"""
        val frames = stream(
            listOf(reasoningAdded) + messageStart + textDelta("Three ") + textDelta("kites") +
                """{"type":"response.output_item.done","output_index":0,"item":$item}""" +
                messageEnd("Three kites") + completed(item, messageItem("Three kites"))
        )

        assertEquals(
            listOf(
                StreamFrame.TextDelta("Three ", 1, MESSAGE_ID),
                StreamFrame.TextDelta("kites", 1, MESSAGE_ID),
                StreamFrame.ReasoningComplete(
                    id = null,
                    content = emptyList(),
                    summary = listOf("Count the kites."),
                    encrypted = "opaque-token",
                    index = 0,
                    providerItemId = REASONING_ID,
                ),
                StreamFrame.TextComplete("Three kites", 1, MESSAGE_ID),
            ),
            frames.dropLast(1),
        )
        assertUsage(frames.last())
    }

    @Test
    fun testRefusalPartsDoNotInterruptTheStream() = runTest {
        val refusal = """{"type":"refusal","refusal":"No kites today."}"""
        val item = """{"id":"$MESSAGE_ID","type":"message","role":"assistant","status":"completed","content":[$refusal]}"""
        val frames = stream(
            listOf(
                contentPart("added", MESSAGE_ID, 0, """{"type":"refusal","refusal":""}"""),
                """{"type":"response.refusal.delta","item_id":"$MESSAGE_ID","output_index":0,"content_index":0,"delta":"No kites today."}""",
                """{"type":"response.refusal.done","item_id":"$MESSAGE_ID","output_index":0,"content_index":0,"refusal":"No kites today."}""",
                contentPart("done", MESSAGE_ID, 0, refusal),
                """{"type":"response.output_item.done","output_index":0,"item":$item}""",
                completed(item),
            )
        )

        assertUsage(frames.last())
    }

    private suspend fun stream(events: List<String>): List<StreamFrame> {
        val created = """{"type":"response.created","response":${response("in_progress", emptyList(), "null")}}"""
        val numbered = (listOf(created) + events).mapIndexed { index, event ->
            JsonObject(Json.parseToJsonElement(event).jsonObject + ("sequence_number" to JsonPrimitive(index))).toString()
        }
        val transport = OpenAIResponsesParityTest.ScriptedResponsesTransport(streamAttempts = ArrayDeque(listOf(numbered)))
        return OpenAILLMClient(OpenAIClientSettings(), transport).executeStreaming(
            Prompt.build("reasoning-stream", OpenAIResponsesParams()) { user("Describe a kite") },
            OpenAIModels.Chat.GPT5,
            listOf(ToolDescriptor("find_kite", "Find a kite")),
        ).toList()
    }

    private fun assertUsage(frame: StreamFrame) {
        val metaInfo = assertIs<StreamFrame.End>(frame).metaInfo
        assertEquals(20, metaInfo.inputTokensCount)
        assertEquals(12, metaInfo.outputTokensCount)
        assertEquals(3, metaInfo.cacheWriteTokensCount)
        assertEquals(5, metaInfo.reasoningTokensCount)
    }

    private val reasoningAdded =
        """{"type":"response.output_item.added","output_index":0,"item":{"id":"$REASONING_ID","type":"reasoning","status":"in_progress","summary":[]}}"""

    private val reasoningStart = listOf(
        reasoningAdded,
        contentPart("added", REASONING_ID, 0, reasoningPart("")),
        summaryPart("added", ""),
    ) + listOf("Pick ", "a colour.").flatMap { delta ->
        listOf(
            """{"type":"response.reasoning_summary_text.delta","item_id":"$REASONING_ID","output_index":0,"summary_index":0,"delta":"$delta"}""",
            """{"type":"response.reasoning_text.delta","item_id":"$REASONING_ID","output_index":0,"content_index":0,"delta":"$delta"}""",
        )
    }

    private val reasoningDeltas: List<StreamFrame> = listOf("Pick ", "a colour.").flatMap { delta ->
        listOf(
            StreamFrame.ReasoningDelta(summary = delta, index = 0, providerItemId = REASONING_ID),
            StreamFrame.ReasoningDelta(text = delta, index = 0, providerItemId = REASONING_ID),
        )
    }

    private val messageStart = listOf(
        """{"type":"response.output_item.added","output_index":1,"item":{"id":"$MESSAGE_ID","type":"message","role":"assistant","phase":null,"status":"in_progress","content":[]}}""",
        contentPart("added", MESSAGE_ID, 1, outputTextPart("")),
    )

    private fun reasoningEnd(encrypted: String?) = listOf(
        """{"type":"response.reasoning_summary_text.done","item_id":"$REASONING_ID","output_index":0,"summary_index":0,"text":"Pick a colour."}""",
        summaryPart("done", "Pick a colour."),
        """{"type":"response.reasoning_text.done","item_id":"$REASONING_ID","output_index":0,"content_index":0,"text":"Pick a colour."}""",
        contentPart("done", REASONING_ID, 0, reasoningPart("Pick a colour.")),
        """{"type":"response.output_item.done","output_index":0,"item":${reasoningItem(encrypted)}}""",
    )

    private fun reasoningComplete(encrypted: String?) = StreamFrame.ReasoningComplete(
        id = null,
        content = listOf("Pick a colour."),
        summary = listOf("Pick a colour."),
        encrypted = encrypted,
        index = 0,
        providerItemId = REASONING_ID,
    )

    private fun messageEnd(text: String) = listOf(
        """{"type":"response.output_text.done","item_id":"$MESSAGE_ID","output_index":1,"content_index":0,"text":"$text","logprobs":[]}""",
        contentPart("done", MESSAGE_ID, 1, outputTextPart(text)),
        """{"type":"response.output_item.done","output_index":1,"item":${messageItem(text)}}""",
    )

    private fun reasoningItem(encrypted: String?): String {
        val encryptedField = encrypted?.let { ",\"encrypted_content\":\"$it\"" }.orEmpty()
        return """{"id":"$REASONING_ID","type":"reasoning","status":"completed","summary":[{"type":"summary_text","text":"Pick a colour."}],"content":[${reasoningPart("Pick a colour.")}]$encryptedField}"""
    }

    private fun messageItem(text: String) =
        """{"id":"$MESSAGE_ID","type":"message","role":"assistant","phase":"final_answer","status":"completed","content":[${outputTextPart(text)}]}"""

    private fun textDelta(text: String) =
        """{"type":"response.output_text.delta","item_id":"$MESSAGE_ID","output_index":1,"content_index":0,"delta":"$text","logprobs":[]}"""

    private fun contentPart(event: String, itemId: String, outputIndex: Int, part: String) =
        """{"type":"response.content_part.$event","item_id":"$itemId","output_index":$outputIndex,"content_index":0,"part":$part}"""

    private fun summaryPart(event: String, text: String) =
        """{"type":"response.reasoning_summary_part.$event","item_id":"$REASONING_ID","output_index":0,"summary_index":0,"part":{"type":"summary_text","text":"$text"}}"""

    private fun reasoningPart(text: String) = """{"type":"reasoning_text","text":"$text"}"""

    private fun outputTextPart(text: String) = """{"type":"output_text","text":"$text","annotations":[],"logprobs":[]}"""

    private fun completed(vararg output: String): String {
        val usage = """{"input_tokens":20,"input_tokens_details":{"cached_tokens":0,"cache_write_tokens":3},
            "output_tokens":12,"output_tokens_details":{"reasoning_tokens":5},"total_tokens":32,
            "cost":0.001,"cost_usd":0.001,"cost_details":{"upstream_inference_cost":0.001},"cache_write_tokens":3}"""
        return """{"type":"response.completed","response":${response("completed", output.toList(), usage)}}"""
    }

    private fun response(status: String, output: List<String>, usage: String) =
        """{"id":"resp_kite","object":"response","created_at":1,"status":"$status","model":"example-model",
            "output":$output,"parallel_tool_calls":true,"text":{"format":{"type":"text"}},"usage":$usage}"""

    private companion object {
        const val REASONING_ID = "rs_kite"
        const val MESSAGE_ID = "msg_kite"
        const val CALL_ITEM_ID = "fc_kite"
    }
}
