package ai.koog.prompt.executor.clients.bedrock.modelfamilies.anthropic

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import ai.koog.prompt.Prompt
import ai.koog.prompt.executor.clients.bedrock.BedrockCacheControl
import ai.koog.prompt.executor.clients.bedrock.BedrockModels
import ai.koog.prompt.executor.clients.bedrock.modelfamilies.BedrockAnthropicInvokeModel
import ai.koog.prompt.executor.clients.bedrock.modelfamilies.BedrockAnthropicInvokeModelContent
import ai.koog.prompt.executor.clients.bedrock.modelfamilies.BedrockAnthropicInvokeModelMessage
import ai.koog.prompt.executor.clients.bedrock.modelfamilies.BedrockAnthropicInvokeModelTool
import ai.koog.prompt.executor.clients.bedrock.modelfamilies.BedrockAnthropicToolChoice
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.PromptCacheControl
import ai.koog.prompt.message.PromptCacheTtl
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.params.LLMParams
import ai.koog.prompt.streaming.StreamFrame
import ai.koog.utils.time.KoogClock
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class BedrockAnthropicClaudeSerializationTest {

    private val mockClock = KoogClock { Instant.DISTANT_FUTURE }

    private val systemMessage = "You are a helpful assistant."
    private val userMessage = "Tell me about Paris."
    private val userMessageQuestion = "What's the weather in Paris?"
    private val userNewMessage = "Hello, who are you?"
    private val assistantMessage = "I'm Claude, an AI assistant created by Anthropic. How can I help you today?"
    private val toolName = "get_weather"
    private val toolDescription = "Get current weather for a city"
    private val toolId = "toolu_01234567"

    @Test
    fun testLegacyInvokeModelDataClassSourceShapesRemainAvailable() {
        val requestConstructor:
            (
                String,
                Int,
                String,
                Double?,
                List<BedrockAnthropicInvokeModelMessage>,
                List<BedrockAnthropicInvokeModelTool>?,
                BedrockAnthropicToolChoice?,
                JsonObject?,
            ) -> BedrockAnthropicInvokeModel = ::BedrockAnthropicInvokeModel
        val textConstructor: (String) -> BedrockAnthropicInvokeModelContent.Text =
            BedrockAnthropicInvokeModelContent::Text
        val callConstructor: (String, String, JsonElement) -> BedrockAnthropicInvokeModelContent.ToolCall =
            BedrockAnthropicInvokeModelContent::ToolCall
        val resultConstructor:
            (String, List<BedrockAnthropicInvokeModelContent>, Boolean) ->
            BedrockAnthropicInvokeModelContent.ToolResult =
            BedrockAnthropicInvokeModelContent::ToolResult
        val tool = BedrockAnthropicInvokeModelTool(name = "tool")
        val request = requestConstructor(
            "bedrock-2023-05-31",
            10,
            "system",
            0.5,
            emptyList(),
            listOf(tool),
            null,
            null,
        )

        assertEquals("system", request.copy(maxTokens = 11).system)
        assertEquals("text", textConstructor("text").text)
        assertEquals("call", callConstructor("id", "call", JsonObject(emptyMap())).name)
        assertEquals(false, resultConstructor("id", emptyList(), false).isError)
        assertEquals("tool", tool.copy(description = "description").name)
    }

    @Test
    fun testCachedTokensAreCountedAsInputInResponsesAndStreams() = runTest {
        val usage = """{"input_tokens":4,"cache_read_input_tokens":11000,"cache_creation_input_tokens":300,"output_tokens":0}"""
        val message = BedrockAnthropicClaudeSerialization.parseAnthropicResponse(
            """{"id":"m","type":"message","role":"assistant","content":[{"type":"text","text":"ok"}],
            "model":"claude","stop_reason":"end_turn","usage":$usage}"""
        )
        val end = BedrockAnthropicClaudeSerialization.transformAnthropicStreamChunks(
            flowOf(
                """{"type":"message_start","message":{"id":"m","type":"message","role":"assistant","content":[],"model":"claude","usage":$usage}}""",
                """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":0}}""",
            )
        ).toList().last() as StreamFrame.End

        for (metaInfo in listOf(message.metaInfo, end.metaInfo)) {
            assertEquals(11_304, metaInfo.inputTokensCount)
            assertEquals(11_304, metaInfo.totalTokensCount)
            assertEquals(11_000, metaInfo.cacheReadTokensCount)
            assertEquals(300, metaInfo.cacheWriteTokensCount)
        }
    }

    @Test
    fun `createAnthropicRequest with basic prompt`() {
        val temperature = 0.7

        val prompt = Prompt.build("test", params = LLMParams(temperature = temperature)) {
            system(systemMessage)
            user(userMessage)
        }

        val request = BedrockAnthropicClaudeSerialization.createAnthropicRequest(prompt, emptyList())

        assertNotNull(request)
        assertEquals(BedrockAnthropicInvokeModel.MAX_TOKENS_DEFAULT, request.maxTokens)
        assertEquals(temperature, request.temperature)

        assertNotNull(request.system)

        val userMessageActual = request.messages[0]
        assertEquals(1, request.messages.size)
        assertTrue(userMessageActual is BedrockAnthropicInvokeModelMessage.User)
        assertEquals(1, userMessageActual.content.size)
        assertEquals(userMessage, (userMessageActual.content[0] as BedrockAnthropicInvokeModelContent.Text).text)
    }

    @Test
    fun testClaudeOpus5InvokeModelRequestOmitsTypedAndAdditionalTemperature() {
        val prompt = Prompt.build(
            "opus-5-temperature",
            params = LLMParams(
                temperature = 0.7,
                additionalProperties = mapOf("temperature" to JsonPrimitive(0.9)),
            ),
        ) {
            user(userMessage)
        }
        val productionJson = Json {
            explicitNulls = false
            encodeDefaults = true
        }

        val encoded = BedrockAnthropicClaudeSerialization.serializeAnthropicRequest(
            prompt = prompt,
            model = BedrockModels.AnthropicClaude5Opus,
            tools = emptyList(),
            requestJson = productionJson,
        )

        assertFalse("temperature" in Json.parseToJsonElement(encoded).jsonObject)
    }

    @Test
    fun testTemperatureCapableClaudeInvokeModelRequestRetainsTemperature() {
        val prompt = Prompt.build("opus-4-6-temperature", params = LLMParams(temperature = 0.7)) {
            user(userMessage)
        }

        val request = BedrockAnthropicClaudeSerialization.createAnthropicRequest(
            prompt = prompt,
            model = BedrockModels.AnthropicClaude46Opus,
            tools = emptyList(),
        )

        assertEquals(0.7, request.temperature)
    }

    @Test
    fun `createAnthropicRequest with conversation history`() {
        val prompt = Prompt.build("test") {
            system(systemMessage)
            user(userNewMessage)
            assistant(assistantMessage)
            user(userMessage)
        }

        val request = BedrockAnthropicClaudeSerialization.createAnthropicRequest(prompt, emptyList())

        assertNotNull(request)

        assertEquals(3, request.messages.size)
        val userMessageActual = request.messages[0]
        val userMessageActual2 = request.messages[2]
        val assistantMessage = request.messages[1]
        assertTrue(userMessageActual is BedrockAnthropicInvokeModelMessage.User)
        assertEquals(
            "Hello, who are you?",
            (userMessageActual.content[0] as BedrockAnthropicInvokeModelContent.Text).text
        )

        assertTrue(assistantMessage is BedrockAnthropicInvokeModelMessage.Assistant)
        assertEquals(
            "I'm Claude, an AI assistant created by Anthropic. How can I help you today?",
            (assistantMessage.content[0] as BedrockAnthropicInvokeModelContent.Text).text
        )

        assertTrue(userMessageActual2 is BedrockAnthropicInvokeModelMessage.User)
        assertEquals(
            "Tell me about Paris.",
            (userMessageActual2.content[0] as BedrockAnthropicInvokeModelContent.Text).text
        )
    }

    @Test
    fun testCodeExecutionReplayFailsDuringBedrockAnthropicConversion() {
        val prompt = Prompt(
            messages = listOf(
                Message.Assistant(
                    parts = listOf(
                        MessagePart.CodeExecution(
                            id = "ci_failed",
                            code = "raise RuntimeError()",
                            containerId = "cntr_123",
                            outputs = listOf(
                                MessagePart.CodeExecution.Output.Logs("before failure"),
                                MessagePart.CodeExecution.Output.Image("https://example.test/failure.png"),
                            ),
                            failure = MessagePart.CodeExecution.Failure.FAILED,
                        )
                    ),
                    metaInfo = ResponseMetaInfo.Empty,
                )
            ),
            id = "code-replay",
        )

        val failure = assertFailsWith<IllegalArgumentException> {
            BedrockAnthropicClaudeSerialization.createAnthropicRequest(prompt, emptyList())
        }

        assertEquals(
            "Bedrock Anthropic cannot replay provider-hosted code execution items",
            failure.message,
        )
    }

    @Test
    fun `createAnthropicRequest with tools`() {
        val tools = listOf(
            ToolDescriptor(
                name = toolName,
                description = toolDescription,
                requiredParameters = listOf(
                    ToolParameterDescriptor("city", "The city name", ToolParameterType.String)
                ),
                optionalParameters = listOf(
                    ToolParameterDescriptor("units", "Temperature units", ToolParameterType.String)
                )
            )
        )

        val prompt = Prompt.build("test", params = LLMParams(toolChoice = LLMParams.ToolChoice.Auto)) {
            user(userMessageQuestion)
        }

        val request = BedrockAnthropicClaudeSerialization.createAnthropicRequest(prompt, tools)

        assertNotNull(request)

        assertNotNull(request.tools)
        assertEquals(1, request.tools.size)
        assertEquals(toolName, request.tools[0].name)
        assertEquals(toolDescription, request.tools[0].description)

        val schema = request.tools[0].inputSchema
        assertNotNull(schema)
    }

    @Test
    fun `createAnthropicRequest with different tool choices`() {
        val tools = listOf(
            ToolDescriptor(
                name = toolName,
                description = toolDescription,
                requiredParameters = listOf(
                    ToolParameterDescriptor("city", "The city name", ToolParameterType.String)
                )
            )
        )

        val promptAuto = Prompt.build("test", params = LLMParams(toolChoice = LLMParams.ToolChoice.Auto)) {
            user(userMessageQuestion)
        }
        val requestAuto = BedrockAnthropicClaudeSerialization.createAnthropicRequest(promptAuto, tools)
        assertEquals("auto", requestAuto.toolChoice?.type)

        val promptNone = Prompt.build("test", params = LLMParams(toolChoice = LLMParams.ToolChoice.None)) {
            user(userMessageQuestion)
        }
        val requestNone = BedrockAnthropicClaudeSerialization.createAnthropicRequest(promptNone, tools)
        assertEquals("none", requestNone.toolChoice?.type)

        val promptRequired = Prompt.build("test", params = LLMParams(toolChoice = LLMParams.ToolChoice.Required)) {
            user(userMessageQuestion)
        }
        val requestRequired = BedrockAnthropicClaudeSerialization.createAnthropicRequest(promptRequired, tools)
        assertEquals("any", requestRequired.toolChoice?.type)

        val promptNamed = Prompt.build("test", params = LLMParams(toolChoice = LLMParams.ToolChoice.Named(toolName))) {
            user(userMessageQuestion)
        }
        val requestNamed = BedrockAnthropicClaudeSerialization.createAnthropicRequest(promptNamed, tools)
        assertTrue(requestNamed.toolChoice is BedrockAnthropicToolChoice)
        assertEquals(toolName, requestNamed.toolChoice.name)
    }

    @Test
    fun `parseAnthropicResponse with text content`() {
        val responseText = "Paris is the capital of France and one of the most visited cities in the world."
        val stopReason = "end_turn"
        val responseJson = """
            {
                "id": "msg_01234567",
                "type": "message",
                "role": "assistant",
                "content": [
                    {
                        "type": "text",
                        "text": "Paris is the capital of France and one of the most visited cities in the world."
                    }
                ],
                "model": "anthropic.claude-3-sonnet-20240229-v1:0",
                "stop_reason": "$stopReason",
                "usage": {
                    "input_tokens": 25,
                    "output_tokens": 20
                }
            }
        """.trimIndent()

        val message = BedrockAnthropicClaudeSerialization.parseAnthropicResponse(responseJson, mockClock)

        assertNotNull(message)
        assertEquals(1, message.parts.size)

        val textPart = assertIs<MessagePart.Text>(message.parts.first())
        assertEquals(responseText, textPart.text)

        assertEquals(stopReason, message.finishReason)

        assertEquals(25, message.metaInfo.inputTokensCount)
        assertEquals(20, message.metaInfo.outputTokensCount)
        assertEquals(45, message.metaInfo.totalTokensCount)
    }

    @Test
    fun `parseAnthropicResponse with tool use content`() {
        val responseJson = """
            {
                "id": "msg_01234567",
                "type": "message",
                "role": "assistant",
                "content": [
                    {
                        "type": "tool_use",
                        "id": "$toolId",
                        "name": "$toolName",
                        "input": {
                            "city": "Paris",
                            "units": "celsius"
                        }
                    }
                ],
                "model": "anthropic.claude-3-sonnet-20240229-v1:0",
                "stop_reason": "tool_use",
                "usage": {
                    "input_tokens": 25,
                    "output_tokens": 15
                }
            }
        """.trimIndent()

        val message = BedrockAnthropicClaudeSerialization.parseAnthropicResponse(responseJson, mockClock)

        assertNotNull(message)
        assertEquals(1, message.parts.size)

        val toolCall = assertIs<MessagePart.Tool.Call>(message.parts.first())

        assertEquals(toolId, toolCall.id)
        assertEquals(toolName, toolCall.tool)
        assertEquals(
            buildJsonObject {
                put("city", JsonPrimitive("Paris"))
                put("units", JsonPrimitive("celsius"))
            },
            toolCall.argsJson
        )

        assertEquals(25, message.metaInfo.inputTokensCount)
        assertEquals(15, message.metaInfo.outputTokensCount)
        assertEquals(40, message.metaInfo.totalTokensCount)
    }

    @Test
    fun `parseAnthropicResponse with multiple content blocks`() {
        val messageText = "I'll check the weather for you."

        val responseJson = """
            {
                "id": "msg_01234567",
                "type": "message",
                "role": "assistant",
                "content": [
                    {
                        "type": "text",
                        "text": "$messageText"
                    },
                    {
                        "type": "tool_use",
                        "id": "$toolId",
                        "name": "$toolName",
                        "input": {
                            "city": "Paris"
                        }
                    }
                ],
                "model": "anthropic.claude-3-sonnet-20240229-v1:0",
                "stop_reason": "tool_use",
                "usage": {
                    "input_tokens": 25,
                    "output_tokens": 30
                }
            }
        """.trimIndent()

        val message = BedrockAnthropicClaudeSerialization.parseAnthropicResponse(responseJson, mockClock)

        assertNotNull(message)
        assertEquals(2, message.parts.size)

        val textPart = assertIs<MessagePart.Text>(message.parts.first())
        assertEquals(messageText, textPart.text)

        val toolCall = assertIs<MessagePart.Tool.Call>(message.parts[1])

        assertEquals(toolId, toolCall.id)
        assertEquals(toolName, toolCall.tool)
        assertEquals(buildJsonObject { put("city", JsonPrimitive("Paris")) }, toolCall.argsJson)
    }

    @Test
    fun testTransformAnthropicStreamChunksEmitsIndexedTextLifecycle() = runTest {
        val chunkJsonStringFlow = flowOf(
            """
                {
                    "type" : "content_block_start",
                    "index" : 0,
                    "content_block" : {
                        "type" : "text",
                        "text" : "hello"
                   }
                }
            """.trimIndent(),
            """
                {
                    "type" : "content_block_delta",
                    "index" : 0,
                    "delta" : {
                        "type" : "text_delta",
                        "text" : "world"
                    }
                }
            """.trimIndent(),
            """
                {
                    "type" : "content_block_stop",
                    "index" : 0
                }
            """.trimIndent(),
        )

        val content =
            BedrockAnthropicClaudeSerialization.transformAnthropicStreamChunks(chunkJsonStringFlow, mockClock).toList()
        val expected = listOf(
            StreamFrame.TextDelta("hello", index = 0),
            StreamFrame.TextDelta("world", index = 0),
            StreamFrame.TextComplete("helloworld", index = 0),
        )
        assertEquals(expected, content)
    }

    @Test
    fun `transformAnthropicStreamChunks with metainfo`() = runTest {
        val stopReason = "end_turn"
        val chunkJsonStringFlow = flowOf(
            """
                {
                    "type" : "message_start",
                    "message" : {
                        "model" : "claude-3-5-haiku-20241022",
                        "id" : "msg_12345",
                        "type" : "message",
                        "role" : "assistant",
                        "content" : [ ],
                        "stop_reason" : null,
                        "stop_sequence" : null,
                        "usage" : {
                            "input_tokens" : 22,
                            "cache_creation_input_tokens" : 0,
                            "cache_read_input_tokens" : 0,
                            "output_tokens" : 3
                        }
                    }
                }
            """.trimIndent(),
            """
                {
                    "type" : "message_delta",
                    "delta" : {
                        "stop_reason" : "$stopReason",
                        "stop_sequence" : null
                    },
                    "usage" : {
                        "output_tokens" : 13
                    }
                }
            """.trimIndent(),
            """
                {
                    "type" : "message_stop",
                    "amazon-bedrock-invocationMetrics" : {
                        "inputTokenCount" : 22,
                        "outputTokenCount" : 13,
                        "invocationLatency" : 536,
                        "firstByteLatency" : 421
                    }
                }
            """.trimIndent()
        )

        val content =
            BedrockAnthropicClaudeSerialization.transformAnthropicStreamChunks(chunkJsonStringFlow, mockClock).toList()
        val expected = listOf(
            StreamFrame.End(
                finishReason = stopReason,
                metaInfo = ResponseMetaInfo.create(
                    clock = mockClock,
                    totalTokensCount = 35,
                    inputTokensCount = 22,
                    outputTokensCount = 13,
                    cacheReadTokensCount = 0,
                    cacheWriteTokensCount = 0,
                )
            )
        )
        assertEquals(expected, content)
    }

    @Test
    fun `transformAnthropicStreamChunks with single tool call`() = runTest {
        val chunkJsonStringFlow = flowOf(
            """
                {
                    "type": "content_block_start",
                    "index": 0,
                    "content_block": {
                        "type": "tool_use",
                        "id": "$toolId",
                        "name": "$toolName",
                        "input": {}
                    }
                }
            """.trimIndent(),
            """
                {
                    "type": "content_block_delta",
                    "index": 0,
                    "delta": {
                        "type": "input_json_delta",
                        "partial_json": "{\"location\":"
                    }
                }
            """.trimIndent(),
            """
                {
                    "type": "content_block_delta",
                    "index": 0,
                    "delta": {
                        "type": "input_json_delta",
                        "partial_json": "\"Paris\"}"
                    }
                }
            """.trimIndent(),
            """
                {
                    "type": "content_block_stop",
                    "index": 0
                }
            """.trimIndent()
        )

        val content =
            BedrockAnthropicClaudeSerialization.transformAnthropicStreamChunks(chunkJsonStringFlow, mockClock).toList()
        val expected = listOf(
            StreamFrame.ToolCallDelta(
                id = toolId,
                name = toolName,
                content = null,
                index = 0
            ),
            StreamFrame.ToolCallDelta(
                id = toolId,
                name = toolName,
                content = "{\"location\":",
                index = 0
            ),
            StreamFrame.ToolCallDelta(
                id = toolId,
                name = toolName,
                content = "\"Paris\"}",
                index = 0
            ),
            StreamFrame.ToolCallComplete(
                id = toolId,
                name = toolName,
                content = "{\"location\":\"Paris\"}",
                index = 0
            )
        )
        assertEquals(expected, content)
    }

    @Test
    fun `createAnthropicRequest with tools serializes type field correctly`() {
        val tools = listOf(
            ToolDescriptor(
                name = toolName,
                description = toolDescription,
                requiredParameters = listOf(
                    ToolParameterDescriptor("city", "The city name", ToolParameterType.String)
                ),
                optionalParameters = listOf(
                    ToolParameterDescriptor("units", "Temperature units", ToolParameterType.String)
                )
            )
        )
        val prompt = Prompt.build("test", params = LLMParams(toolChoice = LLMParams.ToolChoice.Auto)) {
            user(userMessageQuestion)
        }
        val request = BedrockAnthropicClaudeSerialization.createAnthropicRequest(prompt, tools)
        assertNotNull(request)
        assertNotNull(request.tools)
        assertEquals(1, request.tools.size)
        val tool = request.tools[0]
        assertNotNull(tool)
        assertEquals(toolName, tool.name)
        assertEquals(toolDescription, tool.description)
        val schema = tool.inputSchema
        assertNotNull(schema)

        // Verify that the type field is always "object" and gets serialized
        assertEquals("custom", tool.type)

        val props = schema["properties"] as JsonObject
        assertNotNull(props["city"])
        assertNotNull(props["units"])
    }

    @Test
    fun testInvokeModelMapsCacheMarkersAcrossSupportedWireLocations() {
        val prompt = Prompt(
            messages = listOf(
                Message.System(
                    "system",
                    RequestMetaInfo.Empty,
                    PromptCacheControl(cacheable = true, ttl = PromptCacheTtl.OneHour),
                ),
                Message.Assistant(
                    parts = listOf(
                        MessagePart.Tool.Call(
                            id = "call-1",
                            tool = "search",
                            args = buildJsonObject { put("q", JsonPrimitive("koog")) },
                            cacheControl = BedrockCacheControl.OneHour,
                        )
                    ),
                    metaInfo = ResponseMetaInfo.Empty,
                ),
                Message.User(
                    parts = listOf(
                        MessagePart.Tool.Result(
                            id = "call-1",
                            tool = "search",
                            parts = listOf(
                                MessagePart.Text("nested")
                            ),
                            cacheControl = BedrockCacheControl.FiveMinutes,
                        )
                    ),
                    metaInfo = RequestMetaInfo.Empty,
                ),
            ),
            id = "cache-locations",
        )
        val tool = ToolDescriptor(
            name = "search",
            description = "Search",
            cacheControl = BedrockCacheControl.OneHour,
        )

        val productionJson = Json {
            ignoreUnknownKeys = true
            isLenient = true
            explicitNulls = false
            encodeDefaults = true
        }
        val encoded = BedrockAnthropicClaudeSerialization.serializeAnthropicRequest(
            prompt,
            listOf(tool),
            productionJson,
        )
        val contentEncoded = BedrockAnthropicClaudeSerialization.serializeAnthropicRequest(
            Prompt.build("content-cache") {
                user("content", PromptCacheControl(cacheable = true))
            },
            emptyList(),
            productionJson,
        )
        val root = Json.parseToJsonElement(encoded).jsonObject
        val system = root.getValue("system").jsonArray.single().jsonObject
        val wireTool = root.getValue("tools").jsonArray.single().jsonObject
        val call = root.getValue("messages").jsonArray[0].jsonObject
            .getValue("content").jsonArray.single().jsonObject
        val result = root.getValue("messages").jsonArray[1].jsonObject
            .getValue("content").jsonArray.single().jsonObject
        val nestedResultText = result.getValue("content").jsonArray.single().jsonObject
        val content = Json.parseToJsonElement(contentEncoded).jsonObject
            .getValue("messages").jsonArray.single().jsonObject
            .getValue("content").jsonArray.single().jsonObject

        assertEquals("1h", system.getValue("cache_control").jsonObject.getValue("ttl").jsonPrimitive.content)
        assertEquals("1h", wireTool.getValue("cache_control").jsonObject.getValue("ttl").jsonPrimitive.content)
        assertEquals("1h", call.getValue("cache_control").jsonObject.getValue("ttl").jsonPrimitive.content)
        assertEquals("5m", result.getValue("cache_control").jsonObject.getValue("ttl").jsonPrimitive.content)
        assertEquals("5m", content.getValue("cache_control").jsonObject.getValue("ttl").jsonPrimitive.content)
        assertEquals(null, nestedResultText["cache_control"])
        listOf(system, wireTool, call, result, content).forEach { placement ->
            assertEquals(
                "ephemeral",
                placement.getValue("cache_control").jsonObject.getValue("type").jsonPrimitive.content,
            )
        }
    }

    @Test
    fun testInvokeModelMarksSystemPromptAndLatestMessageWhenToolsAreDenied() {
        val prompt = Prompt.build("system-cache", LLMParams(toolChoice = LLMParams.ToolChoice.None)) {
            system("Instructions")
            user("Hello")
        }
        val encoded = BedrockAnthropicClaudeSerialization.serializeAnthropicRequest(
            prompt,
            listOf(ToolDescriptor("search", "Search")),
            Json {
                explicitNulls = false
                encodeDefaults = true
            },
        )

        val request = Json.parseToJsonElement(encoded).jsonObject
        val message = request.getValue("messages").jsonArray.single().jsonObject.getValue("content").jsonArray.single()
        for (block in listOf(request.getValue("system").jsonArray.single(), message)) {
            assertEquals("5m", block.jsonObject.getValue("cache_control").jsonObject.getValue("ttl").jsonPrimitive.content)
        }
        assertEquals(1, request.getValue("tools").jsonArray.size)
        assertEquals("none", request.getValue("tool_choice").jsonObject.getValue("type").jsonPrimitive.content)
    }

    @Test
    fun testInvokeModelRejectsUnsupportedCacheMarkerBeforeWireConstruction() {
        val prompt = Prompt(
            messages = listOf(
                Message.Assistant(
                    part = MessagePart.Reasoning(
                        content = "thought",
                        cacheControl = PromptCacheControl(cacheable = true),
                    ),
                    metaInfo = ResponseMetaInfo.Empty,
                )
            ),
            id = "unsupported-cache-marker",
        )

        val failure = assertFailsWith<IllegalArgumentException> {
            BedrockAnthropicClaudeSerialization.createAnthropicRequest(prompt, emptyList())
        }

        assertEquals(
            "Bedrock InvokeModel cache control is unsupported on this content type",
            failure.message,
        )
    }
}
