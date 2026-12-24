package ai.koog.prompt.executor.clients.openai

import ai.koog.http.client.KoogHttpClientException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.net.URI
import java.net.http.HttpClient

/**
 * GPT-Live with a project key. The browser's data channel may only end the call or mute and unmute its microphone;
 * it still receives all events. [httpClient] is caller-owned and must not follow redirects (the JDK default).
 *
 * Refusals are [KoogHttpClientException] with the status, body and request ID.
 */
public class OpenAILiveVoiceClient(
    apiKey: String,
    private val httpClient: HttpClient = liveVoiceHttpClient(),
    baseUrl: String = "https://api.openai.com",
) : LiveVoiceClient {
    init {
        require(apiKey.isNotBlank() && apiKey.isVisibleAscii()) { "Invalid OpenAI API key" }
    }

    private val headers = mapOf("Authorization" to "Bearer $apiKey")
    private val sessions = "${baseUrl.trimEnd('/')}/v1/live/sessions"

    override suspend fun createSession(sdpOffer: String, options: LiveVoiceOptions): LiveVoiceSession {
        require(sdpOffer.isNotBlank()) { "A WebRTC SDP offer is required" }
        val body = buildJsonObject {
            putJsonObject("session") {
                put("model", options.model ?: "gpt-live-1.2")
                options.instructions?.let { put("instructions", it) }
                val messages = startMessages(null, options.userContext, options.openingInstructions)
                if (messages.isNotEmpty()) put("input", messages)
                options.voice?.let { voice ->
                    putJsonObject("audio") { putJsonObject("output") { put("voice", voice) } }
                }
                options.safetyIdentifier?.let { put("safety_identifier", it) }
                putJsonObject("client") {
                    putJsonObject("data_channel") {
                        putJsonArray("allowed_client_events") {
                            add("session.close")
                            add("session.input_audio.mute")
                            add("session.input_audio.unmute")
                        }
                    }
                }
            }
            putJsonObject("transport") {
                put("type", "webrtc")
                put("sdp", sdpOffer)
            }
        }
        val response = httpClient.postLiveVoice(URI.create(sessions), headers, body).body()
        val answer = try {
            Json.parseToJsonElement(response) as? JsonObject
        } catch (_: SerializationException) {
            null
        }
        val id = answer?.text("session", "id")
        val sdp = answer?.text("transport", "sdp")
        check(id != null && id.isLiveVoiceCallId()) { "OpenAI returned no valid voice call ID" }
        check(sdp != null && sdp.startsWith("v=0")) { "OpenAI returned an invalid SDP answer" }
        return LiveVoiceSession(id, sdp)
    }

    override suspend fun connect(sessionId: String): LiveVoiceConnection {
        require(sessionId.isLiveVoiceCallId()) { "Invalid voice call ID" }
        val uri = URI.create("${sessions.replaceFirst("http", "ws")}/$sessionId/attach")
        return httpClient.attachLiveVoice(uri, headers, OpenAILiveVoiceProtocol)
    }
}

internal object OpenAILiveVoiceProtocol : LiveVoiceProtocol {
    override fun event(message: JsonObject): LiveVoiceEvent? = when (message.text("type")) {
        "session.input_transcript.delta" -> message.text("delta")?.let {
            LiveVoiceEvent.UserTranscript(it, message.milliseconds("start_ms"), message.milliseconds("end_ms"))
        }
        "session.output_transcript.delta" -> message.text("delta")?.let {
            LiveVoiceEvent.AssistantTranscript(it, message.milliseconds("start_ms"), message.milliseconds("end_ms"))
        }
        "session.closed" ->
            LiveVoiceEvent.Ended(message.text("reason"), message.text("usage", "seconds")?.toDoubleOrNull())
        "error" -> LiveVoiceEvent.Failure(message.text("error", "code"), message.text("error", "message"))
        else -> null
    }

    override fun instruction(text: String): List<JsonObject> = listOf(
        buildJsonObject {
            put("type", "session.instructions.append")
            put("delegation_id", JsonNull)
            put("content", text)
        }
    )

    override fun lost(status: Int?, reason: String?, cause: Throwable?): Exception = KoogHttpClientException(
        clientName = LIVE_VOICE_CLIENT_NAME,
        message = "The voice connection was lost" +
            status?.let { " (WebSocket status $it)" }.orEmpty() +
            reason?.takeIf(String::isNotBlank)?.let { ": $it" }.orEmpty(),
        cause = cause,
    )
}
