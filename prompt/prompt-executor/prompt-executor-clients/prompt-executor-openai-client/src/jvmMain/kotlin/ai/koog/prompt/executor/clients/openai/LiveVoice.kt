package ai.koog.prompt.executor.clients.openai

import kotlinx.coroutines.flow.Flow

/**
 * Server-side setup and control of a spoken conversation between a browser and a voice model.
 * The browser owns the microphone, playback, peer connection and data channel. No audio passes through this client's API.
 * Setup and each attachment attempt time out after 30 seconds. Use withTimeout for a shorter deadline.
 * Cancellation cannot undo a call the provider has already accepted.
 */
public interface LiveVoiceClient {
    /**
     * Exchanges the browser's SDP offer and the settings for an SDP answer and a call ID.
     * It is not repeated after a timeout or server error, because that could start a second, billed call.
     */
    public suspend fun createSession(
        sdpOffer: String,
        options: LiveVoiceOptions = LiveVoiceOptions(),
    ): LiveVoiceSession

    /**
     * Opens the server's own connection to a running call, to follow and steer it. Optional: the call works without it.
     * Attach promptly: earlier speech is not returned. The OpenAI API repeats the last 3 seconds on every attachment,
     * so connecting again can repeat text. A call that is still starting can be refused briefly; this retries for about a second.
     * The application must check that its user may access [sessionId].
     */
    public suspend fun connect(sessionId: String): LiveVoiceConnection
}

/**
 * Settings for one call.
 *
 * @property instructions How the voice should behave, including language, pace and patience.
 *   The browser may be able to read this text, so it must not contain secrets.
 * @property openingInstructions What the voice should do first, such as greeting the user.
 *   The model usually follows it, without a guarantee. The browser may be able to read this too.
 * @property voice Provider voice name, fixed for the call. Null keeps the default of the OpenAI API,
 *   or with a Codex login the voice chosen in the ChatGPT account.
 * @property model Null selects the route's default.
 * @property safetyIdentifier Stable, hashed end-user ID for the OpenAI API, at most 128 characters. Codex does not receive it.
 */
public data class LiveVoiceOptions(
    public val instructions: String? = null,
    public val openingInstructions: String? = null,
    public val voice: String? = null,
    public val model: String? = null,
    public val safetyIdentifier: String? = null,
)

/**
 * An accepted call.
 *
 * @property id Opaque call ID for [LiveVoiceClient.connect].
 * @property sdpAnswer Pass to the browser's `RTCPeerConnection.setRemoteDescription`.
 */
public class LiveVoiceSession(public val id: String, public val sdpAnswer: String)

/** The server's connection to one call. */
public interface LiveVoiceConnection : AutoCloseable {
    /**
     * Events in arrival order, for one collector. Completes after a confirmed end, a normal close or [close].
     * Fails when the connection is reported lost, so an incomplete transcript is never mistaken for a finished one.
     * Some losses are never reported, and the flow would then never complete: the JDK's WebSocket client can miss
     * a connection that drops directly after a message, and a network can fall silent. Use withTimeout or [close] to bound the wait.
     */
    public val events: Flow<LiveVoiceEvent>

    /**
     * Asks the voice to say [text] at once and word for word. The model usually does, without a guarantee,
     * and may break off what it is saying. [text] must not be blank.
     * The model receives [text] as part of an instruction, so do not pass untrusted text, such as a user's own words.
     * Call this only once the browser reports that it is connected; earlier speech may not be heard.
     * The OpenAI API accepts up to 500 tokens per call. It reports a refusal later as [LiveVoiceEvent.Failure].
     * Cancellation does not interrupt a message that is already being sent. [close] does.
     */
    public suspend fun say(text: String)

    /** Asks the provider to end the call for everyone. Keep collecting [events] until it completes. */
    public suspend fun end()

    /** Detaches the server. The browser's call continues. */
    override fun close()
}

/** What the server learns about a running call. */
public sealed interface LiveVoiceEvent {
    /** A fragment of what the user said. Append fragments unchanged. */
    public data class UserTranscript(public val text: String) : LiveVoiceEvent

    /** A fragment of what the voice said. Append fragments unchanged. */
    public data class AssistantTranscript(public val text: String) : LiveVoiceEvent

    /** The provider confirmed the end. Codex may only close the connection instead. */
    public data class Ended(public val reason: String?, public val seconds: Double?) : LiveVoiceEvent

    /** A rejected command or moderation notice. The call may continue. Codex withholds [message]. */
    public data class Failure(public val code: String?, public val message: String?) : LiveVoiceEvent
}
