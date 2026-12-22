package ai.koog.integration.tests.client

import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.agent.context.AIAgentLLMContext
import ai.koog.agents.core.dsl.extension.HistoryCompressionStrategy
import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.testing.tools.MockEnvironment
import ai.koog.http.client.HttpClientFactoryResolver
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.clients.LLMClient
import ai.koog.prompt.executor.clients.anthropic.AnthropicModels
import ai.koog.prompt.executor.clients.anthropic.AnthropicParams
import ai.koog.prompt.executor.clients.anthropic.AnthropicVertexClientSettings
import ai.koog.prompt.executor.clients.anthropic.AnthropicVertexLLMClient
import ai.koog.prompt.executor.clients.anthropic.models.AnthropicEffort
import ai.koog.prompt.executor.clients.anthropic.models.AnthropicThinking
import ai.koog.prompt.executor.clients.anthropic.models.AnthropicThinkingDisplay
import ai.koog.prompt.executor.clients.bedrock.BedrockAPIMethod
import ai.koog.prompt.executor.clients.bedrock.BedrockClientSettings
import ai.koog.prompt.executor.clients.bedrock.BedrockLLMClient
import ai.koog.prompt.executor.clients.bedrock.BedrockModels
import ai.koog.prompt.executor.clients.bedrock.converse.BedrockConverseParams
import ai.koog.prompt.executor.llms.MultiLLMPromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.params.LLMParams
import ai.koog.prompt.tokenizer.OnDemandTokenizer
import ai.koog.prompt.tokenizer.SimpleRegexBasedTokenizer
import ai.koog.serialization.kotlinx.KotlinxSerializer
import ai.koog.utils.time.KoogClock
import aws.sdk.kotlin.runtime.auth.credentials.StaticCredentialsProvider
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Checks reported cache reads when an agent denies tools for one turn and then compresses its history. */
class ClaudePromptCacheIntegrationTest {
    @Test
    fun integration_testBedrockConverseKeepsClaudeCache() = runTest(timeout = 240.seconds) {
        val params = BedrockConverseParams(
            maxTokens = 8192,
            additionalProperties = mapOf(
                "thinking" to buildJsonObject { put("type", "adaptive") },
                "output_config" to buildJsonObject { put("effort", "high") },
            ),
        )
        bedrock(BedrockAPIMethod.Converse).use { checkCache(it, BedrockModels.AnthropicClaude56Opus, params) }
    }

    @Test
    fun integration_testBedrockInvokeModelKeepsClaudeCache() = runTest(timeout = 240.seconds) {
        bedrock(BedrockAPIMethod.InvokeModel).use {
            checkCache(it, BedrockModels.AnthropicClaude56Opus, LLMParams(maxTokens = 8192))
        }
    }

    @Test
    fun integration_testVertexKeepsClaudeCache() = runTest(timeout = 240.seconds) {
        val model = AnthropicModels.Opus_5_6
        val settings = AnthropicVertexClientSettings(
            projectId = credential("VERTEX_PROJECT_ID"),
            location = "global",
            modelVersionsMap = mapOf(model to model.id),
        )
        val http = HttpClientFactoryResolver.resolve().create(
            clientName = "ClaudePromptCacheIntegrationTest",
            baseUrl = "https://aiplatform.googleapis.com",
            headers = mapOf("Authorization" to "Bearer ${credential("VERTEX_ACCESS_TOKEN")}"),
            json = Json {
                ignoreUnknownKeys = true
                encodeDefaults = true
                explicitNulls = false
                namingStrategy = JsonNamingStrategy.SnakeCase
            },
        )
        val params = AnthropicParams(
            maxTokens = 8192,
            thinking = AnthropicThinking.Adaptive(AnthropicThinkingDisplay.SUMMARIZED, AnthropicEffort.HIGH),
        )
        AnthropicVertexLLMClient(settings = settings, httpClient = http).use {
            // The global endpoint can route turns to regions with separate caches, so a miss there is not a client fault.
            checkCache(it, model, params, requireCacheReads = false)
        }
    }

    private suspend fun checkCache(client: LLMClient, model: LLModel, params: LLMParams, requireCacheReads: Boolean = true) {
        fun assertCacheRead(response: Message.Assistant, minimum: Int, message: String) {
            if (requireCacheReads) assertTrue((response.metaInfo.cacheReadTokensCount ?: 0) >= minimum, message)
        }
        val executor = MultiLLMPromptExecutor(client)
        val initial = prompt("claude-cache", params = params) {
            system(reference("Archive ${UUID.randomUUID()}. Entries are background only."))
            user(
                "Find how many ordered triples of positive integers a < b < c have a + b + c = 60 and gcd 1. " +
                    "Then call read_probe and report both values."
            )
        }
        val context = AIAgentLLMContext(
            tools = listOf(probeTool),
            prompt = initial,
            model = model,
            responseProcessor = null,
            promptExecutor = executor,
            environment = MockEnvironment(ToolRegistry.EMPTY, executor, KotlinxSerializer()),
            config = AIAgentConfig(initial, model, 10),
            clock = KoogClock.System,
        )
        context.writeSession {
            var response = report("first", requestLLM())
            val call = response.parts.filterIsInstance<MessagePart.Tool.Call>().single()
            appendPrompt { toolResult(tool = call.tool, output = "probe-739", id = call.id) }
            response = report("tool result", requestLLM())
            val established = response.metaInfo.cachedTokens()
            assertTrue(established > MIN_SYSTEM_TOKENS)

            appendPrompt { user("Summarise both results in one sentence.") }
            response = report("tools denied", requestLLMWithoutTools())
            assertTrue(response.parts.none { it is MessagePart.Tool.Call })
            assertCacheRead(response, established, "Denying tools must keep the message cache")

            appendPrompt { user("Reply with the single word READY.") }
            response = report("tools allowed", requestLLM())
            assertCacheRead(response, established, "Allowing tools again must keep the message cache")

            // This cut separates the tool call from its result, which Claude rejects in native form.
            val complete = prompt
            val firstResult = complete.messages.indexOfFirst { message -> message.parts.any { it is MessagePart.Tool.Result } }
            replaceHistoryWithTLDR(
                HistoryCompressionStrategy.FromLastNMessages(complete.messages.size - firstResult),
                preserveMemory = false,
            )
            assertTrue(prompt.messages.last().parts.any { it is MessagePart.Text && it.text.isNotBlank() })
            prompt = complete

            // Structured requests carry no tool definitions, so reasoning from the tool turns must not be sent with them.
            appendPrompt { user("Report the value returned by read_probe.") }
            val structured = requestLLMStructured<ProbeReport>().getOrThrow()
            assertTrue("739" in structured.data.value)
            prompt = complete

            // Claude can answer a denied request with no content. The conversation must still continue.
            appendPrompt { user("Call read_probe again. Reply only with that tool call.") }
            response = report("tool request denied", requestLLMWithoutTools())
            assertTrue(response.parts.none { it is MessagePart.Tool.Call })
            appendPrompt { user("Forget that request. Do not call tools. Reply with the single word CONTINUE.") }
            response = report("after denied request", requestLLM())
            assertTrue(response.parts.any { it is MessagePart.Text })

            replaceHistoryWithTLDR(
                HistoryCompressionStrategy.Budgeted(
                    preserveRecentTurns = 1,
                    maxInputTokens = 100_000,
                    tokenizer = OnDemandTokenizer(SimpleRegexBasedTokenizer()),
                    summaryParams = prompt.params,
                ),
                preserveMemory = false,
            )
            appendPrompt { user("Reply with the single word DONE.") }
            response = report("compressed", requestLLM())
            assertCacheRead(response, MIN_SYSTEM_TOKENS, "A compressed history must still reuse the tools and system prompt")
        }
    }

    private fun ResponseMetaInfo.cachedTokens(): Int =
        (cacheReadTokensCount ?: 0) + (cacheWriteTokensCount ?: 0)

    private fun report(step: String, response: Message.Assistant): Message.Assistant = response.also {
        println(
            "$step: read=${it.metaInfo.cacheReadTokensCount}, write=${it.metaInfo.cacheWriteTokensCount}, " +
                "input=${it.metaInfo.inputTokensCount}, reasoning=${it.parts.any { part -> part is MessagePart.Reasoning }}"
        )
    }

    private fun reference(title: String): String =
        (1..600).joinToString(separator = "\n", prefix = "$title\n") { "Item $it is recorded in ledger ${it * 7}." }

    private fun bedrock(method: BedrockAPIMethod) = BedrockLLMClient(
        identityProvider = StaticCredentialsProvider {
            accessKeyId = credential("AWS_ACCESS_KEY_ID")
            secretAccessKey = credential("AWS_SECRET_ACCESS_KEY")
            sessionToken = System.getenv("AWS_SESSION_TOKEN")?.takeIf(String::isNotBlank)
        },
        settings = BedrockClientSettings(region = System.getenv("AWS_REGION") ?: "us-east-1", apiMethod = method, maxRetries = 0),
    )

    private fun credential(name: String): String =
        System.getenv(name)?.takeIf(String::isNotBlank) ?: error("Set $name to run this live test")

    private val probeTool = ToolDescriptor("read_probe", "Read the probe value. Call this to obtain the value; it cannot be inferred.")

    @Serializable
    private data class ProbeReport(val value: String)

    private companion object {
        const val MIN_SYSTEM_TOKENS = 5_000
    }
}
