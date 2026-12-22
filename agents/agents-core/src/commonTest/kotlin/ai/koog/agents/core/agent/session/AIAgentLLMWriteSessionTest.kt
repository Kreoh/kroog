package ai.koog.agents.core.agent.session

import ai.koog.agents.core.CalculatorChatExecutor.testClock
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.dsl.extension.HistoryCompressionStrategy
import ai.koog.agents.core.dsl.extension.TestLLMExecutor
import ai.koog.agents.core.environment.AIAgentEnvironment
import ai.koog.agents.core.environment.ReceivedToolResult
import ai.koog.agents.core.environment.ToolResultKind
import ai.koog.agents.core.tools.SimpleTool
import ai.koog.agents.core.tools.Tool
import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.core.tools.annotations.InternalAgentToolsApi
import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.Prompt
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.clients.anthropic.AnthropicModels
import ai.koog.prompt.executor.clients.openai.OpenAIChatParams
import ai.koog.prompt.executor.clients.openai.OpenAIModels
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.executor.ollama.client.OllamaModels
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.params.LLMParams
import ai.koog.prompt.processor.ResponseProcessor
import ai.koog.serialization.JSONSerializer
import ai.koog.serialization.kotlinx.KotlinxSerializer
import ai.koog.serialization.kotlinx.toKoogJSONObject
import ai.koog.serialization.typeToken
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(InternalAgentToolsApi::class)
class AIAgentLLMWriteSessionTest {
    companion object {
        val serializer = KotlinxSerializer()
    }

    private fun systemMessage(content: String) = Message.System(content, RequestMetaInfo.create(testClock))
    private fun userMessage(content: String) = Message.User(content, RequestMetaInfo.create(testClock))
    private fun assistantMessage(content: String) = Message.Assistant(content, ResponseMetaInfo.create(testClock))

    private class TestEnvironment(private val toolRegistry: ToolRegistry) : AIAgentEnvironment {

        @OptIn(InternalAgentToolsApi::class)
        override suspend fun executeTool(toolCall: MessagePart.Tool.Call): ReceivedToolResult {
            val tool = toolRegistry.getTool(toolCall.tool)
            val args = tool.decodeArgs(toolCall.argsJson.toKoogJSONObject(), serializer)
            val result = tool.executeUnsafe(args)

            return ReceivedToolResult(
                id = toolCall.id,
                tool = toolCall.tool,
                toolArgs = toolCall.argsJson.toKoogJSONObject(),
                toolDescription = null,
                output = tool.encodeResultToStringUnsafe(result, serializer),
                resultKind = ToolResultKind.Success,
                result = tool.encodeResultUnsafe(result, serializer)
            )
        }

        override suspend fun reportProblem(exception: Throwable) {
            throw exception
        }
    }

    class TestTool : SimpleTool<TestTool.Args>(
        argsType = typeToken<Args>(),
        name = "test-tool",
        description = "A test tool"
    ) {
        @Serializable
        data class Args(
            @property:LLMDescription("Input parameter")
            val input: String
        )

        override suspend fun execute(args: Args): String {
            return "Processed: ${args.input}"
        }
    }

    class CustomTool : Tool<CustomTool.Args, CustomTool.Result>(
        argsType = typeToken<Args>(),
        resultType = typeToken<Result>(),
        descriptor = ToolDescriptor(
            name = "custom-tool",
            description = "A custom tool",
            requiredParameters = listOf(
                ToolParameterDescriptor(
                    name = "input",
                    description = "Input parameter",
                    type = ToolParameterType.String
                )
            )
        )
    ) {
        @Serializable
        data class Args(val input: String)

        @Serializable
        data class Result(
            @property:LLMDescription("Input parameter")
            val output: String
        )

        override suspend fun execute(args: Args): Result {
            return Result("Custom processed: ${args.input}")
        }

        override fun encodeResultToString(result: Result, serializer: JSONSerializer): String {
            return """{"output":"${result.output}"}"""
        }
    }

    private fun createConversationPrompt(id: String = "test-conversation"): Prompt {
        return prompt(id) {
            system("You are a helpful AI assistant that can use tools to accomplish tasks.")
            user("I need help analyzing some data.")
            assistant("I'd be happy to help you analyze your data. What kind of data are we working with?")
            user("I have some text that needs processing.")
            assistant("I'll use the test-tool to process your text.")
            assistant {
                toolCall("call_1", "test-tool", """{"input":"sample data"}""")
            }
            user {
                toolResult("call_1", "test-tool", "Processed: sample data")
            }
            assistant(
                "I've processed your sample data. The result was: Processed: sample data. Would you like me to do anything else with it?"
            )
            user("Can you also use the custom tool to process this data?")
            assistant("Sure, I'll use the custom tool for additional processing.")
            assistant {
                toolCall("call_2", "custom-tool", """{"input":"additional processing"}""")
            }
            user {
                toolResult("call_2", "custom-tool", """{"output":"Custom processed: additional processing"}""")
            }
            assistant(
                "I've completed the additional processing. The custom tool returned: Custom processed: additional processing"
            )
        }
    }

    private fun createSession(
        executor: PromptExecutor,
        tools: List<Tool<*, *>> = listOf(TestTool(), CustomTool()),
        prompt: Prompt = createConversationPrompt(),
        model: LLModel = OllamaModels.Meta.LLAMA_3_2,
        responseProcessor: ResponseProcessor? = null
    ): AIAgentLLMWriteSession {
        val toolRegistry = ToolRegistry {
            tools.forEach { tool(it) }
        }

        val toolDescriptors = tools.map { it.descriptor }
        val environment = TestEnvironment(toolRegistry)
        val config = AIAgentConfig(
            prompt = prompt,
            model = model,
            maxAgentIterations = 10
        )

        return AIAgentLLMWriteSession(
            environment = environment,
            executor = executor,
            tools = toolDescriptors,
            toolRegistry = toolRegistry,
            prompt = prompt,
            model = model,
            responseProcessor = responseProcessor,
            config = config,
            clock = testClock
        )
    }

    @Test
    fun testRequestLLM() = runTest {
        val mockExecutor = getMockExecutor(serializer, clock = testClock) {
            mockLLMAnswer("This is a test response").asDefaultResponse
        }

        val session = createSession(mockExecutor)
        val initialMessageCount = session.prompt.messages.size

        val response = session.requestLLM()

        assertEquals("This is a test response", assertIs<MessagePart.Text>(response.parts.single()).text)
        assertEquals(initialMessageCount + 1, session.prompt.messages.size)
        assertEquals(assistantMessage("This is a test response"), session.prompt.messages.last())
    }

    @Test
    fun testRequestLLMWithoutTools() = runTest {
        val mockExecutor = getMockExecutor(serializer, clock = testClock) {
            mockLLMAnswer("Response without tools").asDefaultResponse
        }

        val session = createSession(mockExecutor)
        val initialMessageCount = session.prompt.messages.size

        val response = session.requestLLMWithoutTools()

        assertEquals("Response without tools", assertIs<MessagePart.Text>(response.parts.single()).text)
        assertEquals(initialMessageCount + 1, session.prompt.messages.size)
        assertEquals(assistantMessage("Response without tools"), session.prompt.messages.last())
    }

    @Test
    fun testWithoutToolsPreservesAstraResponsesHistoryAndRestoresChoiceOnNextTurn() = runTest {
        val requests = mutableListOf<Pair<Prompt, List<ToolDescriptor>>>()
        val executor = TestLLMExecutor { prompt, tools -> requests.add(prompt to tools) }
        val history = createConversationPrompt()
        val astra = OpenAIModels.Chat.GPT6_2Astra.copy(id = "astra-deployment")
        val session = createSession(executor, prompt = history, model = astra)
        session.requestLLMWithoutTools()
        session.requestLLM()
        val (disabled, definitions) = requests.first()
        assertEquals(listOf("test-tool", "custom-tool"), definitions.map { it.name })
        assertEquals(history.messages, disabled.messages)
        assertEquals(LLMParams.ToolChoice.None, disabled.params.toolChoice)
        assertEquals(definitions, requests.last().second)
        assertEquals(history.params.toolChoice, requests.last().first.params.toolChoice)

        createSession(executor, prompt = history.withParams(OpenAIChatParams()), model = astra).requestLLMWithoutTools()
        val (chat, chatTools) = requests.last()
        assertTrue(chatTools.isEmpty())
        assertTrue(chat.messages.flatMap { it.parts }.none { it is MessagePart.Tool })
    }

    private fun bedrockModel(id: String) =
        LLModel(LLMProvider.Bedrock, id, listOf(LLMCapability.Completion, LLMCapability.Tools))

    @Test
    fun testWithoutToolsPreservesClaudeHistoryAndRestoresChoiceOnNextTurn() = runTest {
        val models = listOf(
            AnthropicModels.Opus_5_6,
            AnthropicModels.Sonnet_4_6,
            AnthropicModels.Fable_5.copy(id = "claude-fable-5@20260701"),
            bedrockModel("anthropic.claude-opus-5-6"),
            bedrockModel("us.anthropic.claude-opus-5-6"),
            bedrockModel("global.anthropic.claude-sonnet-4-6"),
        )
        val params = LLMParams(
            toolChoice = LLMParams.ToolChoice.Auto,
            additionalProperties = mapOf("tool_choice" to JsonPrimitive("raw"), "custom" to JsonPrimitive("kept")),
        )
        for (model in models) {
            val requests = mutableListOf<Pair<Prompt, List<ToolDescriptor>>>()
            val executor = TestLLMExecutor { prompt, tools -> requests.add(prompt to tools) }
            val history = createConversationPrompt().withParams(params)
            val session = createSession(executor, prompt = history, model = model)

            session.requestLLMWithoutTools()
            session.requestLLM()

            val (disabled, definitions) = requests.first()
            val (enabled, nextDefinitions) = requests.last()
            assertEquals(listOf("test-tool", "custom-tool"), definitions.map { it.name }, model.id)
            assertEquals(history.messages, disabled.messages, model.id)
            assertEquals(LLMParams.ToolChoice.None, disabled.params.toolChoice, model.id)
            assertEquals(mapOf("custom" to JsonPrimitive("kept")), disabled.params.additionalProperties, model.id)
            assertEquals(definitions, nextDefinitions, model.id)
            assertEquals(history.messages, enabled.messages.dropLast(1), model.id)
            assertEquals(params, enabled.params, model.id)
        }
    }

    @Test
    fun testWithoutToolsOmitsDefinitionsWhenToolCallsCannotBeDenied() = runTest {
        val tools = listOf(TestTool(), CustomTool())
        val claude = AnthropicModels.Opus_5_6
        val cases = listOf(
            bedrockModel("us.amazon.nova-pro-v1:0") to tools,
            bedrockModel("us.meta.llama3-3-70b-instruct-v1:0") to tools,
            claude.copy(provider = LLMProvider.OpenRouter, id = "anthropic/claude-opus-5") to tools,
            OllamaModels.Meta.LLAMA_3_2 to tools,
            claude.copy(capabilities = listOf(LLMCapability.Completion)) to tools,
            claude to emptyList(),
        )
        for ((model, registered) in cases) {
            val requests = mutableListOf<Pair<Prompt, List<ToolDescriptor>>>()
            val executor = TestLLMExecutor { prompt, definitions -> requests.add(prompt to definitions) }
            createSession(executor, tools = registered, model = model).requestLLMWithoutTools()

            val (sent, definitions) = requests.single()
            assertTrue(definitions.isEmpty(), model.id)
            assertNull(sent.params.toolChoice, model.id)
            assertTrue(sent.messages.flatMap { it.parts }.none { it is MessagePart.Tool }, model.id)
        }
    }

    private val thinking = MessagePart.Reasoning(content = listOf("Private thinking"), encrypted = "signature")

    private fun toolCall(id: String, tool: String = "test-tool") = MessagePart.Tool.Call(id, tool, """{"input":"$id"}""")
    private fun toolResult(id: String, tool: String = "test-tool") = MessagePart.Tool.Result(id, tool, "Result $id")

    private fun assistantTurn(vararg parts: MessagePart.ResponsePart) =
        Message.Assistant(parts.toList(), ResponseMetaInfo.create(testClock))

    private fun userTurn(vararg parts: MessagePart.RequestPart) =
        Message.User(parts.toList(), RequestMetaInfo.create(testClock))

    private fun historyOf(vararg messages: Message) = prompt("history") { }.withMessages { messages.toList() }

    @Test
    fun testWithoutToolsKeepsClaudeDefinitionsAndReasoningForPairedToolCalls() = runTest {
        val histories = listOf(
            historyOf(userMessage("Start"), assistantTurn(thinking, toolCall("a")), userTurn(toolResult("a"))),
            // Parallel results arrive in any order, in one user message or in several consecutive ones.
            historyOf(
                userMessage("Start"),
                assistantTurn(thinking, toolCall("a"), toolCall("b", "custom-tool")),
                assistantTurn(),
                systemMessage("Instructions"),
                userTurn(toolResult("b", "custom-tool")),
                userTurn(toolResult("a"), MessagePart.Text("Continue")),
                userMessage("Finish"),
            ),
        )
        for (history in histories) {
            val requests = mutableListOf<Pair<Prompt, List<ToolDescriptor>>>()
            val executor = TestLLMExecutor { prompt, tools -> requests.add(prompt to tools) }
            createSession(executor, prompt = history, model = AnthropicModels.Opus_5_6).requestLLMWithoutTools()

            val (sent, definitions) = requests.single()
            assertEquals(listOf("test-tool", "custom-tool"), definitions.map { it.name })
            assertEquals(history.messages, sent.messages)
            assertEquals(LLMParams.ToolChoice.None, sent.params.toolChoice)
        }
    }

    @Test
    fun testWithoutToolsSendsUnpairedClaudeToolMessagesAsTextWithoutReasoning() = runTest {
        val start = userMessage("Start")
        val histories = mapOf(
            "result without a call" to
                historyOf(userTurn(toolResult("a")), assistantTurn(thinking, MessagePart.Text("Done"))),
            "trailing call" to historyOf(start, assistantTurn(thinking, toolCall("a"))),
            "call answered by text" to historyOf(start, assistantTurn(thinking, toolCall("a")), userMessage("Stop")),
            "text ahead of the result" to
                historyOf(start, assistantTurn(thinking, toolCall("a")), userMessage("Wait"), userTurn(toolResult("a"))),
            "one of two calls answered" to
                historyOf(start, assistantTurn(thinking, toolCall("a"), toolCall("b")), userTurn(toolResult("a"))),
            "result repeated" to
                historyOf(start, assistantTurn(thinking, toolCall("a")), userTurn(toolResult("a"), toolResult("a"))),
            "call followed by another assistant message" to historyOf(
                start,
                assistantTurn(thinking, toolCall("a")),
                assistantTurn(toolCall("b")),
                userTurn(toolResult("a"), toolResult("b")),
            ),
        )
        val models = listOf(AnthropicModels.Opus_5_6, bedrockModel("us.anthropic.claude-opus-5-6"))
        for (model in models) {
            for ((case, history) in histories) {
                val requests = mutableListOf<Pair<Prompt, List<ToolDescriptor>>>()
                val executor = TestLLMExecutor { prompt, tools -> requests.add(prompt to tools) }
                val session = createSession(executor, prompt = history, model = model)
                session.requestLLMWithoutTools()

                val (sent, definitions) = requests.single()
                val parts = sent.messages.flatMap { it.parts }
                assertTrue(definitions.isEmpty(), case)
                assertNull(sent.params.toolChoice, case)
                assertTrue(parts.none { it is MessagePart.Tool || it is MessagePart.Reasoning }, case)
                assertTrue(parts.any { it is MessagePart.Text && "\"a\"" in it.text }, case)
                assertEquals(history.messages, session.prompt.messages.dropLast(1), case)
            }
        }
    }

    @Test
    fun testWithoutToolsKeepsReasoningOfOtherProvidersWithUnpairedToolMessages() = runTest {
        val requests = mutableListOf<Pair<Prompt, List<ToolDescriptor>>>()
        val executor = TestLLMExecutor { prompt, tools -> requests.add(prompt to tools) }
        val history = historyOf(userTurn(toolResult("a")), assistantTurn(thinking, MessagePart.Text("Done")))
        for (model in listOf(OpenAIModels.Chat.GPT6_2Astra, OllamaModels.Meta.LLAMA_3_2)) {
            createSession(executor, prompt = history, model = model).requestLLMWithoutTools()
        }

        val (astra, llama) = requests
        assertEquals(history.messages, astra.first.messages)
        assertEquals(2, astra.second.size)
        assertEquals(history.messages.last(), llama.first.messages.last())
        assertTrue(llama.second.isEmpty())
    }

    @Serializable
    private data class Verdict(val value: String)

    @Test
    fun testStructuredClaudeRequestsLeaveOutReasoningFromTurnsWithTools() = runTest {
        val plain = historyOf(userMessage("Start"), assistantTurn(thinking, MessagePart.Text("Done")), userMessage("Judge"))
        val toolTurn = historyOf(userMessage("Start"), assistantTurn(thinking, toolCall("a")), userTurn(toolResult("a")))
        val tools = listOf<Tool<*, *>>(TestTool(), CustomTool())
        val claude = AnthropicModels.Opus_5_6
        val cases = listOf(
            Triple(claude, tools, toolTurn) to false,
            Triple(claude, tools, plain) to false,
            Triple(claude, emptyList<Tool<*, *>>(), toolTurn) to false,
            Triple(claude, emptyList<Tool<*, *>>(), plain) to true,
            Triple(bedrockModel("us.anthropic.claude-opus-5-6"), tools, toolTurn) to false,
            Triple(OpenAIModels.Chat.GPT6_2Astra, tools, toolTurn) to true,
        )
        for ((case, keepsReasoning) in cases) {
            val (model, registered, history) = case
            val requests = mutableListOf<Pair<Prompt, List<ToolDescriptor>>>()
            val executor = TestLLMExecutor { prompt, definitions -> requests.add(prompt to definitions) }
            val session = createSession(executor, tools = registered, prompt = history, model = model)
            session.requestLLMStructured(Verdict.serializer())

            val (sent, definitions) = requests.single()
            val parts = sent.messages.flatMap { it.parts }
            assertTrue(definitions.isEmpty(), model.id)
            assertTrue(parts.none { it is MessagePart.Tool }, model.id)
            assertEquals(keepsReasoning, parts.any { it is MessagePart.Reasoning }, model.id)
            assertTrue(session.prompt.messages.any { message -> message.parts.any { it is MessagePart.Reasoning } }, model.id)
        }
    }

    @Test
    fun testCompressionOfClaudeHistoryCutBetweenToolCallAndResult() = runTest {
        val requests = mutableListOf<Pair<Prompt, List<ToolDescriptor>>>()
        val executor = TestLLMExecutor { prompt, tools -> requests.add(prompt to tools) }
        val history = historyOf(
            systemMessage("Instructions"),
            userMessage("Start"),
            assistantTurn(thinking, toolCall("a")),
            userTurn(toolResult("a")),
            assistantTurn(thinking, MessagePart.Text("Done")),
        )
        val session = createSession(executor, prompt = history, model = AnthropicModels.Opus_5_6)
        session.replaceHistoryWithTLDR(HistoryCompressionStrategy.FromLastNMessages(2))

        val (sent, definitions) = requests.single()
        assertTrue(definitions.isEmpty())
        val sentParts = sent.messages.flatMap { it.parts }
        assertTrue(sentParts.none { it is MessagePart.Tool || it is MessagePart.Reasoning })
        assertTrue(sentParts.any { it is MessagePart.Text && "Result a" in it.text })
        assertEquals(
            history.messages.take(2) + assistantMessage("TLDR #1: Summary of conversation history"),
            session.prompt.messages,
        )
    }

    @Test
    fun testEmptySummaryFailsCompressionAndKeepsPrompt() = runTest {
        val strategies = listOf(
            HistoryCompressionStrategy.WholeHistory,
            HistoryCompressionStrategy.WholeHistoryMultipleSystemMessages,
            HistoryCompressionStrategy.FromLastNMessages(3),
            HistoryCompressionStrategy.FromTimestamp(testClock.now()),
        ).map { it to 1 } + (HistoryCompressionStrategy.Chunked(4) to 2)
        for ((strategy, emptyResponse) in strategies) {
            val executor = TestLLMExecutor(summary = { if (it == emptyResponse) " \n" else "Partial summary" })
            // A trailing call is dropped from the summary request, so this also covers putting it back.
            val history = createConversationPrompt().withMessages { it + assistantTurn(toolCall("call_3")) }
            val session = createSession(executor, prompt = history, model = AnthropicModels.Opus_5_6)

            val failure = assertFailsWith<IllegalStateException> { session.replaceHistoryWithTLDR(strategy) }

            assertContains(failure.message.orEmpty(), "History compression returned an empty text summary (finishReason=")
            assertEquals(emptyResponse, executor.tldrCount)
            assertEquals(history, session.prompt)
        }
    }

    @Test
    fun testCallTool() = runTest {
        val mockExecutor = getMockExecutor(serializer) {
            mockLLMAnswer("Tool response").asDefaultResponse
        }

        val testTool = TestTool()
        val session = createSession(mockExecutor, listOf(testTool))

        val result = session.callTool(testTool, TestTool.Args("test input"))

        assertTrue(result.isSuccessful())
        assertEquals("Processed: test input", result.asSuccessful().result)
    }

    @Test
    fun testCallToolByName() = runTest {
        val mockExecutor = getMockExecutor(serializer) {
            mockLLMAnswer("Tool response").asDefaultResponse
        }

        val testTool = TestTool()
        val session = createSession(mockExecutor, listOf(testTool))

        val result = session.callTool("test-tool", TestTool.Args("test input"))

        assertTrue(result.isSuccessful())
        assertEquals("Processed: test input", result.asSuccessful().result)
    }

    @Test
    fun testCallToolRaw() = runTest {
        val mockExecutor = getMockExecutor(serializer) {
            mockLLMAnswer("Tool response").asDefaultResponse
        }

        val testTool = TestTool()
        val session = createSession(mockExecutor, listOf(testTool))

        val result = session.callToolRaw("test-tool", TestTool.Args("test input"))

        assertEquals("Processed: test input", result)
    }

    @Test
    fun testFindTool() = runTest {
        val mockExecutor = getMockExecutor(serializer) {
            mockLLMAnswer("Tool response").asDefaultResponse
        }

        val testTool = TestTool()
        val session = createSession(mockExecutor, listOf(testTool))

        val safeTool = session.findTool(TestTool::class)
        assertNotNull(safeTool)

        val result = safeTool.execute(TestTool.Args("test input"), serializer)
        assertTrue(result.isSuccessful())
        assertEquals("Processed: test input", result.asSuccessful().result)
    }

    @Test
    fun testCustomTool() = runTest {
        val mockExecutor = getMockExecutor(serializer) {
            mockLLMAnswer("Custom tool response").asDefaultResponse
        }

        val customTool = CustomTool()
        val session = createSession(mockExecutor, listOf(customTool))

        val result = session.callTool(customTool, CustomTool.Args("test input"))

        assertTrue(result.isSuccessful())
        assertEquals("Custom processed: test input", result.asSuccessful().result.output)
    }

    @Test
    fun testAppendPrompt() = runTest {
        val mockExecutor = getMockExecutor(serializer) {
            mockLLMAnswer("Updated prompt response").asDefaultResponse
        }

        val initialPrompt = prompt("test", clock = testClock) {
            system("Initial system message")
            user("Initial user message")
        }

        val session = createSession(mockExecutor, prompt = initialPrompt)

        session.appendPrompt {
            user("Additional user message")
        }

        assertEquals(3, session.prompt.messages.size)
        assertEquals(systemMessage("Initial system message"), session.prompt.messages[0])
        assertEquals(userMessage("Initial user message"), session.prompt.messages[1])
        assertEquals(userMessage("Additional user message"), session.prompt.messages[2])

        val response = session.requestLLM()
        assertEquals("Updated prompt response", assertIs<MessagePart.Text>(response.parts.single()).text)
    }

    @Test
    fun testRewritePrompt() = runTest {
        val mockExecutor = getMockExecutor(serializer) {
            mockLLMAnswer("Rewritten prompt response").asDefaultResponse
        }

        val initialPrompt = prompt("test", clock = testClock) {
            system("Initial system message")
            user("Initial user message")
        }

        val session = createSession(mockExecutor, prompt = initialPrompt)

        session.rewritePrompt { _ ->
            prompt("rewritten", clock = testClock) {
                system("Rewritten system message")
                user("Rewritten user message")
            }
        }

        assertEquals(2, session.prompt.messages.size)
        assertEquals(systemMessage("Rewritten system message"), session.prompt.messages[0])
        assertEquals(userMessage("Rewritten user message"), session.prompt.messages[1])

        val response = session.requestLLM()
        assertEquals("Rewritten prompt response", assertIs<MessagePart.Text>(response.parts.single()).text)
    }

    @Test
    fun testChangeModel() = runTest {
        val mockExecutor = getMockExecutor(serializer) {
            mockLLMAnswer("Changed model response").asDefaultResponse
        }

        val initialModel = OllamaModels.Meta.LLAMA_3_2
        val newModel = OllamaModels.Meta.LLAMA_4

        val session = createSession(mockExecutor, model = initialModel)
        assertEquals(initialModel, session.model)

        session.changeModel(newModel)
        assertEquals(newModel, session.model)

        val response = session.requestLLM()
        assertEquals("Changed model response", assertIs<MessagePart.Text>(response.parts.single()).text)
    }

    @Test
    fun testChangeLLMParams() = runTest {
        val mockExecutor = getMockExecutor(serializer) {
            mockLLMAnswer("Changed params response").asDefaultResponse
        }

        val session = createSession(mockExecutor)

        session.changeLLMParams(LLMParams(temperature = 0.5))
        assertEquals(0.5, session.prompt.params.temperature)

        val response = session.requestLLM()
        assertEquals("Changed params response", assertIs<MessagePart.Text>(response.parts.single()).text)
    }

    @Test
    fun testRequestLLMMultipleOnlyCallingTools() = runTest {
        val thinkingContent = "<thinking>I need to use a tool</thinking>"
        val testTool = TestTool()

        val mockExecutor = getMockExecutor(serializer, clock = testClock) {
            // Simulate [Assistant, ToolCall] sequence
            mockLLMMixedResponse(
                toolCalls = listOf(testTool to TestTool.Args("test")),
                responses = listOf(thinkingContent)
            ) onCondition { true }
        }

        val session = createSession(mockExecutor, listOf(testTool))

        val response = session.requestLLMOnlyCallingTools()

        // Response is a single Message.Assistant with text and tool call parts
        assertEquals(thinkingContent, assertIs<MessagePart.Text>(response.parts[0]).text)
        assertEquals("test-tool", assertIs<MessagePart.Tool.Call>(response.parts[1]).tool)

        // Verify that the message was appended to the prompt history
        val lastMessage = assertIs<Message.Assistant>(session.prompt.messages.last())
        assertEquals(thinkingContent, assertIs<MessagePart.Text>(lastMessage.parts[0]).text)
        assertEquals("test-tool", assertIs<MessagePart.Tool.Call>(lastMessage.parts[1]).tool)
    }

    @Test
    // This behavior is not supported for non-list responses from "requestLLM..." methods
    // The test was passing due to a bug in the requestLLMOnlyCallingTools implementation
    // See KG-663
    // TODO(): remove the test after deprecating non-list responses from LLM
    @Ignore
    fun testRequestLLMOnlyCallingToolsWithThinking() = runTest {
        val thinkingContent = "<thinking>Checking file...</thinking>"
        val testTool = TestTool()

        val mockExecutor = getMockExecutor(serializer, clock = testClock) {
            mockLLMMixedResponse(
                toolCalls = listOf(testTool to TestTool.Args("test")),
                responses = listOf(thinkingContent)
            ) onCondition { true }
        }

        val session = createSession(mockExecutor, listOf(testTool))

        val response = session.requestLLMOnlyCallingTools()

        // It should strictly return the ToolCall (fixing the bug), skipping the thinking message
        val toolCallPart = response.parts.filterIsInstance<MessagePart.Tool.Call>().firstOrNull()
        assertNotNull(toolCallPart, "Expected response to contain a Tool Call, not just the thinking message")
        assertEquals("test-tool", toolCallPart.tool)

        // It should still persist the message with tool call in history
        val lastMessage = assertIs<Message.Assistant>(session.prompt.messages.last())
        assertEquals("test-tool", lastMessage.parts.filterIsInstance<MessagePart.Tool.Call>().first().tool)
    }

    @Test
    fun testRequestLLMOnlyCallingToolsWithMultipleToolCalls() = runTest {
        val testTool = TestTool()

        val mockExecutor = getMockExecutor(serializer, clock = testClock) {
            // Simulate model returning multiple tool calls (parallel tool calling)
            mockLLMMixedResponse(
                toolCalls = listOf(
                    testTool to TestTool.Args("first"),
                    testTool to TestTool.Args("second")
                ),
                responses = emptyList()
            ) onCondition { true }
        }

        val session = createSession(mockExecutor, listOf(testTool))

        val response = session.requestLLMOnlyCallingTools()

        // Should return a Message.Assistant containing tool call parts
        assertIs<Message.Assistant>(response)
        val toolCallParts = response.parts.filterIsInstance<MessagePart.Tool.Call>()
        assertTrue(toolCallParts.isNotEmpty())
        assertEquals("test-tool", toolCallParts.first().tool)

        // The message should be added to the history
        val lastMessage = assertIs<Message.Assistant>(session.prompt.messages.last())
        val lastToolCallParts = lastMessage.parts.filterIsInstance<MessagePart.Tool.Call>()
        assertTrue(lastToolCallParts.isNotEmpty())
        assertContains(lastToolCallParts.first().args, "first")
    }

    @Test
    fun testRequestLLMForceOneToolUpdatesMessageHistoryCorrectly() = runTest {
        val testTool = TestTool()

        val mockExecutor = getMockExecutor(clock = testClock, serializer = serializer) {
            // Simulate model returning multiple tool calls (parallel tool calling)
            mockLLMMixedResponse(
                toolCalls = listOf(
                    testTool to TestTool.Args("tool"),
                ),
                responses = emptyList()
            ) onCondition { true }
        }

        val session = createSession(mockExecutor, listOf(testTool))

        val response = session.requestLLMForceOneTool(testTool.descriptor)

        // Should return the tool call
        assertIs<Message.Assistant>(response)
        val toolCallPart = assertIs<MessagePart.Tool.Call>(
            response.parts.filterIsInstance<MessagePart.Tool.Call>().single()
        )
        assertEquals("test-tool", toolCallPart.tool)

        // The tool call should be added to the history
        val lastMessage = assertIs<Message.Assistant>(session.prompt.messages.last())
        val lastToolCallPart = assertIs<MessagePart.Tool.Call>(
            lastMessage.parts.filterIsInstance<MessagePart.Tool.Call>().single()
        )
        assertContains(lastToolCallPart.args, "tool")

        assertNotEquals(
            lastMessage,
            session.prompt.messages.dropLast(1).last(),
            "Tool call should not be added to the history twice"
        )
    }

    @Test
    fun testRequestLLMForceOneToolSkipsNonToolMessages() = runTest {
        val testTool = TestTool()

        val mockExecutor = getMockExecutor(clock = testClock, serializer = serializer) {
            mockLLMMixedResponse(
                toolCalls = listOf(
                    testTool to TestTool.Args("tool"),
                ),
                responses = listOf("message")
            ) onCondition { true }
        }

        val session = createSession(mockExecutor)

        val response = session.requestLLMForceOneTool(TestTool().descriptor)

        assertIs<Message.Assistant>(response)
        assertTrue(response.parts.filterIsInstance<MessagePart.Tool.Call>().isNotEmpty())
    }
}
