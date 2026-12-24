package ai.koog.prompt.executor.clients.openai

import ai.koog.http.client.KoogHttpClientException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.future.await
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.net.http.WebSocketHandshakeException
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.CompletionException
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.coroutines.resumeWithException
import java.util.concurrent.Flow as JdkFlow

internal const val LIVE_VOICE_CLIENT_NAME = "LiveVoiceClient"
private const val TIMEOUT_SECONDS = 30L
private const val MAX_BODY_BYTES = 1_048_576
private val callId = Regex("[A-Za-z0-9_-]+")

internal fun liveVoiceHttpClient(): HttpClient =
    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()

/** The wire vocabulary of one connection. An implementation may keep state between events. */
internal interface LiveVoiceProtocol {
    /** Returns null for audio copies and for events that callers do not need. */
    fun event(message: JsonObject): LiveVoiceEvent?

    /** Messages that tell the model to do something at once. */
    fun instruction(text: String): List<JsonObject>

    fun lost(status: Int? = null, reason: String? = null, cause: Throwable? = null): Exception
}

/** Call IDs enter an address that carries a credential. */
internal fun String.isLiveVoiceCallId(): Boolean = callId.matches(this)

/** Text without this request often stays unspoken, because the model treats it as information only. */
internal fun spokenRequest(text: String): String = "Immediately say the following exactly and in full: $text"

/** The messages before the call. The opening instruction comes last, because the voice should act on it. */
internal fun startMessages(instructions: String?, userContext: String?, opening: String?): JsonArray = buildJsonArray {
    listOf("developer" to instructions, "user" to userContext, "developer" to opening).forEach { (role, text) ->
        if (text == null) return@forEach
        addJsonObject {
            put("type", "message")
            put("role", role)
            put("content", inputText(text))
        }
    }
}

internal fun inputText(text: String): JsonArray = buildJsonArray {
    addJsonObject {
        put("type", "input_text")
        put("text", text)
    }
}

internal fun JsonObject.text(vararg path: String): String? =
    (path.fold<String, JsonElement?>(this) { element, name -> (element as? JsonObject)?.get(name) } as? JsonPrimitive)
        ?.contentOrNull

internal fun JsonObject.milliseconds(name: String): Long? = text(name)?.toLongOrNull()

/** Sends the setup request once. Every failure is a [KoogHttpClientException]. */
internal suspend fun HttpClient.postLiveVoice(
    uri: URI,
    headers: Map<String, String>,
    body: JsonObject,
): HttpResponse<String> {
    val request = HttpRequest.newBuilder(uri)
        .header("Content-Type", "application/json")
        .apply { headers.forEach { (name, value) -> header(name, value) } }
        .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
        .build()
    return exchange(request)
}

/** Sends a request once and cancels it with the caller. Every failure is a [KoogHttpClientException]. */
internal suspend fun HttpClient.exchange(
    request: HttpRequest,
    timeoutSeconds: Long = TIMEOUT_SECONDS,
): HttpResponse<String> {
    val exchange = sendAsync(request) { LimitedBody() }
    val response = try {
        // HttpRequest.timeout stops at the response headers. This limit also covers the body.
        exchange.copy().orTimeout(timeoutSeconds, TimeUnit.SECONDS).await()
    } catch (failure: IOException) {
        throw unanswered(failure)
    } catch (failure: TimeoutException) {
        throw unanswered(failure)
    } finally {
        exchange.cancel(true)
    }
    if (response.statusCode() !in 200..299) throw refused(response)
    return response
}

/** Reads text up to a size that no expected answer reaches, and fails instead of buffering more. */
private class LimitedBody(
    private val text: HttpResponse.BodySubscriber<String> = HttpResponse.BodySubscribers.ofString(Charsets.UTF_8),
) : HttpResponse.BodySubscriber<String> by text {
    private lateinit var subscription: JdkFlow.Subscription
    private var remaining = MAX_BODY_BYTES

    override fun onSubscribe(subscription: JdkFlow.Subscription) {
        this.subscription = subscription
        text.onSubscribe(subscription)
    }

    override fun onNext(item: List<ByteBuffer>) {
        remaining -= item.sumOf(ByteBuffer::remaining)
        if (remaining >= 0) return text.onNext(item)
        subscription.cancel()
        text.onError(IOException("The answer is too large"))
    }
}

/** Attaches to a call. A call that is still starting is refused with 404 or 503, and attaching cannot start another one. */
internal suspend fun HttpClient.attachLiveVoice(
    uri: URI,
    headers: Map<String, String>,
    protocol: LiveVoiceProtocol,
): LiveVoiceConnection {
    for (wait in listOf(100L, 300L, 800L)) {
        try {
            return openLiveVoice(uri, headers, protocol)
        } catch (failure: KoogHttpClientException) {
            if (failure.statusCode != 404 && failure.statusCode != 503) throw failure
        }
        delay(wait)
    }
    return openLiveVoice(uri, headers, protocol)
}

private suspend fun HttpClient.openLiveVoice(
    uri: URI,
    headers: Map<String, String>,
    protocol: LiveVoiceProtocol,
): LiveVoiceConnection {
    val listener = LiveVoiceListener(protocol)
    val builder = newWebSocketBuilder().connectTimeout(Duration.ofSeconds(TIMEOUT_SECONDS))
    headers.forEach { (name, value) -> builder.header(name, value) }
    return suspendCancellableCoroutine { continuation ->
        // Cancelling the JDK's future would lose the socket, so a late one is aborted here instead.
        builder.buildAsync(uri, listener).whenComplete { socket, failure ->
            if (failure == null) {
                continuation.resume(LiveVoiceSocket(socket, listener, protocol)) { _, _, _ -> socket.abort() }
            } else {
                val cause = (failure as? CompletionException)?.cause ?: failure
                continuation.resumeWithException(
                    if (cause is WebSocketHandshakeException) refused(cause.response) else unanswered(cause)
                )
            }
        }
    }
}

private fun refused(response: HttpResponse<*>) = KoogHttpClientException(
    clientName = LIVE_VOICE_CLIENT_NAME,
    statusCode = response.statusCode(),
    errorBody = response.body() as? String,
    responseHeaders = response.headers().map(),
    requestId = response.headers().firstValue("x-request-id").orElse(null),
)

private fun unanswered(cause: Throwable) = KoogHttpClientException(
    clientName = LIVE_VOICE_CLIENT_NAME,
    message = "The voice request failed or timed out",
    cause = cause,
)

internal class LiveVoiceListener(private val protocol: LiveVoiceProtocol) : WebSocket.Listener {
    private val frames = StringBuilder()
    private val queue = Channel<LiveVoiceEvent>(Channel.UNLIMITED)
    val events: Flow<LiveVoiceEvent> = queue.receiveAsFlow()

    fun finish(failure: Throwable? = null) {
        queue.close(failure)
    }

    override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
        frames.append(data)
        if (last) {
            val message = Json.parseToJsonElement(frames.toString()).jsonObject
            frames.setLength(0)
            protocol.event(message)?.let { event ->
                queue.trySend(event)
                if (event is LiveVoiceEvent.Ended) {
                    finish()
                    webSocket.detach()
                }
            }
        }
        webSocket.request(1)
        return null
    }

    /** The JDK also reports a dropped connection here, with status 1006. */
    override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
        finish(if (statusCode == WebSocket.NORMAL_CLOSURE) null else protocol.lost(statusCode, reason))
        return null
    }

    override fun onError(webSocket: WebSocket, error: Throwable) {
        finish(protocol.lost(cause = error))
    }
}

internal class LiveVoiceSocket(
    private val socket: WebSocket,
    private val listener: LiveVoiceListener,
    private val protocol: LiveVoiceProtocol,
) : LiveVoiceConnection {
    private val sending = Mutex()
    override val events: Flow<LiveVoiceEvent> = listener.events

    override suspend fun say(text: String) {
        require(text.isNotBlank()) { "The voice needs text to say" }
        instruct(spokenRequest(text))
    }

    override suspend fun instruct(text: String) {
        require(text.isNotBlank()) { "The voice needs an instruction" }
        // The JDK refuses half a surrogate pair with the same exception as a lost connection. This replaces it with "?".
        send(protocol.instruction(text.encodeToByteArray().decodeToString()))
    }

    override suspend fun end() = send(listOf(buildJsonObject { put("type", "session.close") }))

    override fun close() {
        listener.finish()
        // A close frame waits behind an unfinished send, which a stalled network can hold indefinitely.
        if (sending.isLocked) socket.abort() else socket.detach()
    }

    private suspend fun send(messages: List<JsonObject>) = sending.withLock {
        // The JDK rejects a send while another is unfinished, so a cancelled caller must not release the lock early.
        withContext(NonCancellable) {
            try {
                messages.forEach { socket.sendText(it.toString(), true).await() }
            } catch (failure: IOException) {
                // The JDK may not have reported this loss, so the collector of events learns of it here.
                throw protocol.lost(cause = failure).also(listener::finish)
            }
        }
    }
}

/** Closes only this connection. The call has its own end command. */
private fun WebSocket.detach() {
    sendClose(WebSocket.NORMAL_CLOSURE, "").whenComplete { _, _ -> abort() }
}
