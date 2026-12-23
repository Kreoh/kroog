package ai.koog.prompt.executor.clients.openai

import ai.koog.http.client.KoogHttpClientException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.net.URI
import java.net.http.HttpClient
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/**
 * ChatGPT account voice. Credentials are reloaded for each request; login and renewal stay with the caller.
 * No way to limit the browser's commands is known on this route.
 *
 * The provider does not document this route, so it can change without notice. The account token is sent to
 * `chatgpt.com` for setup and to `api.openai.com` for [connect]. The HTTP client is caller-owned and must not
 * follow redirects (the JDK default).
 *
 * Refusals are [CodexAuthenticationException] or [CodexTransportException], without the provider's text.
 */
public class CodexLiveVoiceClient internal constructor(
    private val credentials: CodexCredentialSource,
    private val httpClient: HttpClient,
    private val setupBaseUrl: String,
    private val attachBaseUrl: String,
) : LiveVoiceClient {
    public constructor(
        credentials: CodexCredentialSource,
        httpClient: HttpClient = liveVoiceHttpClient(),
    ) : this(credentials, httpClient, "https://chatgpt.com/backend-api/codex", "wss://api.openai.com")

    override suspend fun createSession(sdpOffer: String, options: LiveVoiceOptions): LiveVoiceSession {
        require(sdpOffer.isNotBlank()) { "A WebRTC SDP offer is required" }
        val uri = URI.create("$setupBaseUrl/realtime/calls?intent=quicksilver&architecture=avas")
        val body = buildJsonObject {
            put("sdp", sdpOffer)
            putJsonObject("session") {
                options.model?.let { put("model", it) }
                put("instructions", options.instructions.orEmpty())
                options.voice?.let { voice ->
                    putJsonObject("audio") { putJsonObject("output") { put("voice", voice) } }
                }
                putJsonObject("delegation") {
                    put("type", "client")
                    put("ack_filler", false)
                }
                // Codex accepts the instructions field but the voice does not follow it, only developer messages.
                val messages = listOfNotNull(options.instructions, options.openingInstructions)
                if (messages.isNotEmpty()) put("initial_items", developerMessages(messages))
            }
        }
        val response = authorised { httpClient.postLiveVoice(uri, it, body) }
        val id = response.headers().firstValue("Location").orElse("").substringBefore('?').split('/')
            .lastOrNull { it.startsWith("rtc_") || uuid.matches(it) }
        if (id == null || !id.isLiveVoiceCallId()) throw CodexTransportException("Codex returned no valid voice call ID")
        val answer = response.body()
        if (!answer.startsWith("v=0")) throw CodexTransportException("Codex returned an invalid SDP answer")
        return LiveVoiceSession(id, answer)
    }

    override suspend fun connect(sessionId: String): LiveVoiceConnection {
        require(sessionId.isLiveVoiceCallId()) { "Invalid voice call ID" }
        val uri = URI.create("$attachBaseUrl/v1/live/$sessionId")
        return authorised { httpClient.attachLiveVoice(uri, it, CodexLiveVoiceProtocol()) }
    }

    /** Repeats a request once after a 401, and only if the caller has renewed the token meanwhile. */
    private suspend fun <T> authorised(request: suspend (headers: Map<String, String>) -> T): T {
        val current = credentials.load()
        return try {
            try {
                request(current.voiceHeaders())
            } catch (failure: KoogHttpClientException) {
                if (failure.statusCode != 401) throw failure
                val renewed = credentials.load()
                if (renewed.accessToken == current.accessToken) throw failure
                request(renewed.voiceHeaders())
            }
        } catch (failure: KoogHttpClientException) {
            throw when (val status = failure.statusCode) {
                401, 403 -> CodexAuthenticationException(
                    "Codex authentication rejected. Refresh the configured account with the Codex CLI and retry."
                )
                null -> CodexTransportException("Codex voice request failed or timed out")
                else -> CodexTransportException("Codex voice request failed (HTTP $status)")
            }
        }
    }

    private fun CodexCredentials.voiceHeaders() = identityHeaders() + ("openai-alpha" to "quicksilver=v2")

    private companion object {
        val uuid = Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
    }
}

internal class CodexLiveVoiceProtocol : LiveVoiceProtocol {
    /** The text already emitted for each speaker's current turn. */
    private val turns = mutableMapOf<String, String>()

    override fun event(message: JsonObject): LiveVoiceEvent? = when (message.text("type")) {
        "input_transcript.added" -> message.text("item", "text")?.let { transcript(USER, it) }
        "output_transcript.added" -> message.text("item", "text")?.let { transcript(ASSISTANT, it) }
        "turn.done" -> message.text("turn", "role")?.let { role ->
            missingEnd(turns.remove(role).orEmpty(), message.text("turn", "transcript").orEmpty())
                ?.let { spoken(role, it) }
        }
        "session.closed" ->
            LiveVoiceEvent.Ended(message.text("reason"), message.text("usage", "seconds")?.toDoubleOrNull())
        "error" -> LiveVoiceEvent.Failure(message.text("error", "code"), null)
        else -> null
    }

    private fun transcript(role: String, text: String): LiveVoiceEvent? {
        turns[role] = turns[role].orEmpty() + text
        return spoken(role, text)
    }

    /** The final text can hold words or punctuation that no fragment carried. A final that differs earlier is not repeated. */
    private fun missingEnd(emitted: String, final: String): String? =
        final.takeIf { it.startsWith(emitted) }?.removePrefix(emitted)?.takeIf(String::isNotEmpty)

    private fun spoken(role: String, text: String): LiveVoiceEvent? = when (role) {
        USER -> LiveVoiceEvent.UserTranscript(text)
        ASSISTANT -> LiveVoiceEvent.AssistantTranscript(text)
        else -> null
    }

    override fun speech(text: String): List<JsonObject> = spokenRequest(text).chunkedByUtf8Bytes(500).map { chunk ->
        buildJsonObject {
            put("type", "session.context.append")
            put("content", inputText(chunk))
        }
    }

    override fun lost(status: Int?, reason: String?, cause: Throwable?): Exception =
        CodexTransportException("Codex voice connection was lost" + status?.let { " (WebSocket status $it)" }.orEmpty())

    private companion object {
        const val USER = "user"
        const val ASSISTANT = "assistant"
    }
}

/** The encoder stops before a character that does not fit, so no character is split. */
private fun String.chunkedByUtf8Bytes(limit: Int): List<String> {
    val encoder = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPLACE)
    val input = CharBuffer.wrap(this)
    return buildList {
        while (input.hasRemaining()) {
            val start = input.position()
            encoder.encode(input, ByteBuffer.allocate(limit), true)
            add(this@chunkedByUtf8Bytes.substring(start, input.position()))
        }
    }
}
