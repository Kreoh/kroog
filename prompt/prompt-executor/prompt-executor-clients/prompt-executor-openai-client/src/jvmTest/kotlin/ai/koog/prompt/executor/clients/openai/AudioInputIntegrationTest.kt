package ai.koog.prompt.executor.clients.openai

import ai.koog.http.client.java.JavaKoogHttpClient
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.clients.LLMClient
import ai.koog.prompt.executor.clients.openai.base.models.ReasoningEffort
import ai.koog.prompt.executor.clients.openai.models.ReasoningConfig
import ai.koog.prompt.message.MessagePart
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Explicit paid checks. AUDIO_INPUT_FILE is the path of a short recording, and AUDIO_INPUT_TEXT is what it says.
 * The file extension selects the audio type. OPENAI_BASE_URL selects a regional address.
 */
@Execution(ExecutionMode.SAME_THREAD)
@EnabledIfEnvironmentVariable(named = "AUDIO_INPUT_FILE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "AUDIO_INPUT_TEXT", matches = ".+")
class AudioInputIntegrationTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "OPEN_AI_API_TEST_KEY", matches = ".+")
    fun integration_testOpenAIRecording() = transcribes("OpenAI") {
        OpenAILLMClient(
            apiKey = System.getenv("OPEN_AI_API_TEST_KEY"),
            settings = OpenAIClientSettings(baseUrl = System.getenv("OPENAI_BASE_URL") ?: "https://api.openai.com"),
            httpClientFactory = JavaKoogHttpClient.Factory(),
        )
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CODEX_AUTH_FILE", matches = ".+")
    fun integration_testCodexRecording() = transcribes("Codex") {
        CodexLLMClient(
            CodexAuthFileSource(java.nio.file.Path.of(System.getenv("CODEX_AUTH_FILE"))),
            JavaKoogHttpClient.Factory(),
        )
    }

    private fun transcribes(route: String, client: () -> LLMClient) = runTest(timeout = 180.seconds) {
        client().use {
            val response = it.execute(
                prompt(
                    "audio-input-live",
                    params = OpenAIResponsesParams(reasoning = ReasoningConfig(effort = ReasoningEffort.LOW)),
                ) {
                    user {
                        audio(Path(System.getenv("AUDIO_INPUT_FILE")))
                        text("Reply with only the words spoken in this recording.")
                    }
                },
                OpenAIModels.Chat.GPT6_3Astra,
            )
            println("$route usage: input=${response.metaInfo.inputTokensCount}, output=${response.metaInfo.outputTokensCount}")
            val transcript = response.parts.filterIsInstance<MessagePart.Text>().joinToString("") { part -> part.text }
            assertTrue(System.getenv("AUDIO_INPUT_TEXT").letters() in transcript.letters(), transcript)
        }
    }

    private fun String.letters(): String = lowercase().filter(Char::isLetterOrDigit)
}
