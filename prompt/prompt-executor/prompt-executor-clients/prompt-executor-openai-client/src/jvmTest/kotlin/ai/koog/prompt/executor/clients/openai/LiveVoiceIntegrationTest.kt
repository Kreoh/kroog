package ai.koog.prompt.executor.clients.openai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds
import kotlin.io.path.exists
import kotlin.io.path.moveTo
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Explicit paid calls with a real browser, which a separate script drives.
 * LIVE_VOICE_DIR is a new directory for each call, holding the browser's `offer.sdp`. The test adds `answer.sdp`.
 * The script creates `connected` once the greeting has been heard, plays a recording that asks for the tutor's name,
 * and creates `finished` when the call should end. OPENAI_BASE_URL selects a regional address
 * and LIVE_VOICE_MODEL another model.
 */
@Execution(ExecutionMode.SAME_THREAD)
@EnabledIfEnvironmentVariable(named = "LIVE_VOICE_DIR", matches = ".+")
class LiveVoiceIntegrationTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "OPEN_AI_API_TEST_KEY", matches = ".+")
    fun integration_testOpenAIVoice() {
        val events = converse(
            OpenAILiveVoiceClient(
                apiKey = System.getenv("OPEN_AI_API_TEST_KEY"),
                baseUrl = System.getenv("OPENAI_BASE_URL") ?: "https://api.openai.com",
            ),
            voice = "senda",
        )
        assertTrue(events.filterIsInstance<LiveVoiceEvent.Ended>().single().seconds!! > 0)
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CODEX_AUTH_FILE", matches = ".+")
    fun integration_testCodexVoice() {
        converse(CodexLiveVoiceClient(CodexAuthFileSource(Path.of(System.getenv("CODEX_AUTH_FILE")))), voice = null)
    }

    private fun converse(client: LiveVoiceClient, voice: String?): List<LiveVoiceEvent> = runBlocking {
        withTimeout(3.minutes) {
            val directory = Path.of(System.getenv("LIVE_VOICE_DIR"))
            val session = client.createSession(
                directory.resolve("offer.sdp").readText(),
                LiveVoiceOptions(
                    instructions = "Your name is Clara and you are a Spanish tutor. Answer by yourself, briefly and in Spanish.",
                    openingInstructions = "Greet the learner now in Spanish, then pause and listen.",
                    voice = voice,
                    model = System.getenv("LIVE_VOICE_MODEL"),
                ),
            )
            // The move makes the complete answer appear at once.
            directory.resolve("answer.tmp").apply { writeText(session.sdpAnswer) }.moveTo(directory.resolve("answer.sdp"))
            client.connect(session.id).use { call ->
                val events = mutableListOf<LiveVoiceEvent>()
                val following = async {
                    call.events.collect {
                        println(it)
                        events += it
                    }
                }
                directory.awaitFile("connected")
                call.say("Hoy hace buen tiempo.")
                directory.awaitFile("finished")
                call.end()
                following.await()
                assertTrue(events.any { it is LiveVoiceEvent.UserTranscript })
                val spoken = events.filterIsInstance<LiveVoiceEvent.AssistantTranscript>().joinToString("") { it.text }
                assertTrue("buen tiempo" in spoken, "The requested sentence is missing: $spoken")
                assertTrue("Clara" in spoken, "The instructions had no effect: $spoken")
                events
            }
        }
    }

    private suspend fun Path.awaitFile(name: String) = runInterruptible(Dispatchers.IO) {
        fileSystem.newWatchService().use { watcher ->
            register(watcher, StandardWatchEventKinds.ENTRY_CREATE)
            while (!resolve(name).exists()) {
                watcher.take().apply {
                    pollEvents()
                    reset()
                }
            }
        }
    }
}
