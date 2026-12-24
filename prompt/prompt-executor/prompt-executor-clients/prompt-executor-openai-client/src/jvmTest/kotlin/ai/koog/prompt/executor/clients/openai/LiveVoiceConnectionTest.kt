package ai.koog.prompt.executor.clients.openai

import ai.koog.http.client.KoogHttpClientException
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.Authenticator
import java.net.CookieHandler
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Duration
import java.util.Base64
import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiveVoiceConnectionTest {
    private val userText = LiveVoiceEvent.UserTranscript("Hola, buenos días")
    private val voiceText = LiveVoiceEvent.AssistantTranscript(" ¿Qué tal?")
    private val ended = LiveVoiceEvent.Ended("close_requested", 12.5)

    @Test
    fun testOpenAIEventsFromSplitFrames() = runTest {
        val call = FakeCall(OpenAILiveVoiceProtocol)
        call.receiveSplit("""{"type":"session.started"}""")
        call.receiveSplit("""{"type":"session.input_transcript.delta","delta":"Hola, buenos días","start_ms":1,"end_ms":900}""")
        call.receiveSplit("""{"type":"session.output_audio.delta","delta":"AAAA"}""")
        call.receiveSplit("""{"type":"session.output_transcript.delta","delta":" ¿Qué tal?"}""")
        call.receiveSplit("""{"type":"error","error":{"code":"too_long","message":"Too many tokens"}}""")
        call.receiveSplit("""{"type":"session.closed","reason":"close_requested","usage":{"seconds":12.5}}""")

        val failure = LiveVoiceEvent.Failure("too_long", "Too many tokens")
        assertEquals(listOf(userText.copy(startMs = 1, endMs = 900), voiceText, failure, ended), call.connection.events.toList())
        assertEquals(18, call.socket.requested)
        assertEquals(1000, call.socket.closeStatus)
        assertTrue(call.socket.aborted)
    }

    @Test
    fun testCodexEventsFromSplitFrames() = runTest {
        val call = FakeCall(CodexLiveVoiceProtocol())
        call.receiveSplit("""{"type":"session.started"}""")
        call.receiveSplit("""{"type":"input_transcript.added","item":{"text":"Hola, buenos días"}}""")
        call.receiveSplit("""{"type":"output_audio.delta","audio":"AAAA"}""")
        call.receiveSplit("""{"type":"output_transcript.added","item":{"text":" ¿Qué tal?"}}""")
        call.receiveSplit("""{"type":"error","error":{"code":"too_long","message":"private provider text"}}""")
        call.receiveSplit("""{"type":"session.closed","reason":"close_requested","usage":{"seconds":12.5}}""")

        val failure = LiveVoiceEvent.Failure("too_long", null)
        assertEquals(listOf(userText, voiceText, failure, ended), call.connection.events.toList())
    }

    @Test
    fun testNormalCloseCompletesEvents() = runTest {
        for (protocol in protocols()) {
            val call = FakeCall(protocol)
            call.listener.onClose(call.socket, 1000, "")
            assertEquals(emptyList(), call.connection.events.toList())
        }
    }

    @Test
    fun testOtherCloseStatusesFailEvents() = runTest {
        for (status in listOf(1005, 1006, 1008, 1011)) {
            val openAI = FakeCall(OpenAILiveVoiceProtocol)
            openAI.listener.onClose(openAI.socket, status, "provider reason")
            val refusal = assertFailsWith<KoogHttpClientException> { openAI.connection.events.toList() }
            assertTrue(refusal.message!!.contains("$status"))
            assertTrue(refusal.message!!.contains("provider reason"))

            val codex = FakeCall(CodexLiveVoiceProtocol())
            codex.listener.onClose(codex.socket, status, "provider reason")
            val failure = assertFailsWith<CodexTransportException> { codex.connection.events.toList() }
            assertTrue(failure.message!!.contains("$status"))
            assertHides(failure, "provider reason")
        }
    }

    @Test
    fun testTransportErrorFailsEventsWithoutCodexDetails() = runTest {
        val openAI = FakeCall(OpenAILiveVoiceProtocol)
        openAI.listener.onError(openAI.socket, IOException("broken"))
        assertIs<IOException>(assertFailsWith<KoogHttpClientException> { openAI.connection.events.toList() }.cause)

        val codex = FakeCall(CodexLiveVoiceProtocol())
        codex.listener.onError(codex.socket, IOException("provider text"))
        assertHides(assertFailsWith<CodexTransportException> { codex.connection.events.toList() }, "provider text")
    }

    @Test
    fun testCloseDetachesWithoutEndingCall() = runTest {
        for (protocol in protocols()) {
            val call = FakeCall(protocol)
            call.connection.close()
            call.listener.onClose(call.socket, 1006, "")

            assertEquals(emptyList(), call.connection.events.toList())
            assertEquals(emptyList(), call.socket.sent)
            assertEquals(1000, call.socket.closeStatus)
            assertTrue(call.socket.aborted)
        }
    }

    @Test
    fun testEndAsksProviderToCloseSession() = runTest {
        for (protocol in protocols()) {
            val call = FakeCall(protocol)
            call.connection.end()
            assertEquals(listOf("""{"type":"session.close"}"""), call.socket.sent)
            assertNull(call.socket.closeStatus)
        }
    }

    @Test
    fun testOpenAIInstructionIsSentUnchanged() = runTest {
        val call = FakeCall(OpenAILiveVoiceProtocol)
        call.connection.instruct("Say that again more simply.")
        assertEquals(
            listOf("""{"type":"session.instructions.append","delegation_id":null,"content":"Say that again more simply."}"""),
            call.socket.sent,
        )
    }

    @Test
    fun testBlankSpeechIsRejected() = runTest {
        for (protocol in protocols()) {
            val call = FakeCall(protocol)
            assertFailsWith<IllegalArgumentException> { call.connection.say(" \n") }
            assertFailsWith<IllegalArgumentException> { call.connection.instruct(" \n") }
            assertEquals(emptyList(), call.socket.sent)
        }
    }

    @Test
    fun testSendsNeverOverlap() = runTest {
        val call = FakeCall(OpenAILiveVoiceProtocol)
        val first = CompletableFuture<WebSocket>()
        call.socket.nextSend = first
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) { call.connection.say("one") }
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) { call.connection.say("two") }
        cancelled.cancel()
        runCurrent()
        assertEquals(1, call.socket.sent.size)

        first.complete(call.socket)
        waiting.join()
        assertEquals(
            listOf(
                spoken("one"),
                spoken("two"),
            ),
            call.socket.sent,
        )
    }

    private fun spoken(text: String) = """{"type":"session.instructions.append","delegation_id":null,""" +
        """"content":"Immediately say the following exactly and in full: $text"}"""

    @Test
    fun testCloseReleasesUnfinishedSend() = runTest {
        val call = FakeCall(OpenAILiveVoiceProtocol)
        call.socket.nextSend = CompletableFuture()
        val speaking = async(start = CoroutineStart.UNDISPATCHED) {
            assertFailsWith<KoogHttpClientException> { call.connection.say("one") }
        }
        call.connection.close()
        speaking.await()
        assertTrue(call.socket.aborted)
    }

    @Test
    fun testFailedSendIsReported() = runTest {
        val openAI = FakeCall(OpenAILiveVoiceProtocol)
        openAI.socket.nextSend = CompletableFuture.failedFuture(IOException("Output closed"))
        assertFailsWith<KoogHttpClientException> { openAI.connection.say("one") }
        assertFailsWith<KoogHttpClientException> { openAI.connection.events.toList() }

        val codex = FakeCall(CodexLiveVoiceProtocol())
        codex.socket.nextSend = CompletableFuture.failedFuture(IOException("transport text"))
        assertHides(assertFailsWith<CodexTransportException> { codex.connection.say("one") }, "transport text")
        assertHides(assertFailsWith<CodexTransportException> { codex.connection.events.toList() }, "transport text")
    }

    @Test
    fun testHalfACharacterIsReplacedInSpeech() = runTest {
        for (protocol in listOf(OpenAILiveVoiceProtocol, CodexLiveVoiceProtocol())) {
            val call = FakeCall(protocol)
            call.connection.say("Good evening \uD83C")
            val message = call.socket.sent.single()
            message.encodeToByteArray(throwOnInvalidSequence = true)
            assertTrue("Good evening ?" in message)
        }
    }

    @Test
    fun testCodexSpeechIsSplitBetweenCharacters() = runTest {
        for (text in listOf("a" + "я".repeat(600), "ab" + "你好".repeat(300), "a" + "\uD83C\uDF0D".repeat(200))) {
            val call = FakeCall(CodexLiveVoiceProtocol())
            call.connection.say(text)
            val parts = call.socket.sent.map { message ->
                val body = Json.parseToJsonElement(message).jsonObject
                assertEquals("session.context.append", body.text("type"))
                val part = body.getValue("content").jsonArray.single().jsonObject
                assertEquals("input_text", part.text("type"))
                part.text("text")!!
            }
            assertTrue(parts.size > 1)
            assertTrue(parts.all { it.encodeToByteArray(throwOnInvalidSequence = true).size <= 500 })
            assertEquals("Immediately say the following exactly and in full: $text", parts.joinToString(""))
        }
    }

    @Test
    fun testMalformedMessageFailsEvents() = runTest {
        HandshakeServer {
            accept()
            text("private provider text")
            awaitDisconnect()
        }.use { server ->
            codexClient(server).connect("rtc_1").use { call ->
                val failure = assertFailsWith<CodexTransportException> { call.events.toList() }
                assertHides(failure, "private provider text")
            }
        }
    }

    /** No message comes first, because the JDK can miss a drop that directly follows one. */
    @Test
    fun testDroppedIdleConnectionFailsEvents() = runTest {
        assertIs<KoogHttpClientException>(
            failureAfterDrop { OpenAILiveVoiceClient("test-key", baseUrl = it.httpUrl) }
        )
        assertIs<CodexTransportException>(failureAfterDrop(::codexClient))
    }

    private suspend fun failureAfterDrop(client: (HandshakeServer) -> LiveVoiceClient): Throwable {
        val attached = CompletableFuture<Unit>()
        return HandshakeServer {
            accept()
            attached.join()
        }.use { server ->
            client(server).connect("live_1").use { call ->
                attached.complete(Unit)
                assertFailsWith<Exception> { call.events.toList() }
            }
        }
    }

    @Test
    fun testCancellingHandshakeAbortsSocket() = runTest {
        val arrived = CompletableDeferred<Unit>()
        val release = CompletableFuture<Unit>()
        val disconnected = CompletableDeferred<Unit>()
        HandshakeServer {
            arrived.complete(Unit)
            release.join()
            accept()
            awaitDisconnect()
            disconnected.complete(Unit)
        }.use { server ->
            val job = launch { OpenAILiveVoiceClient("test-key", baseUrl = server.httpUrl).connect("live_1") }
            arrived.await()
            job.cancelAndJoin()
            release.complete(Unit)
            disconnected.await()
        }
    }

    private fun protocols() = listOf(OpenAILiveVoiceProtocol, CodexLiveVoiceProtocol())

    private fun codexClient(server: HandshakeServer) = CodexLiveVoiceClient(
        { CodexCredentials("token", "account") },
        liveVoiceHttpClient(),
        "http://unused.invalid",
        server.url,
    )
}

/** Checks the message, causes and suppressed failures. */
internal fun assertHides(failure: Throwable, vararg secrets: String) {
    val text = failure.stackTraceToString()
    secrets.forEach { assertFalse(it in text) }
}

internal fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

/** A connection whose JDK side is driven by the test. */
internal class FakeCall(protocol: LiveVoiceProtocol) {
    val socket = FakeWebSocket()
    val listener = LiveVoiceListener(protocol)
    val connection: LiveVoiceConnection = LiveVoiceSocket(socket, listener, protocol)

    fun receive(message: String) {
        listener.onText(socket, message, true)
    }

    fun receiveSplit(message: String) {
        val third = message.length / 3
        listener.onText(socket, message.substring(0, third), false)
        listener.onText(socket, message.substring(third, 2 * third), false)
        listener.onText(socket, message.substring(2 * third), true)
    }
}

internal class FakeWebSocket : WebSocket {
    val sent = mutableListOf<String>()
    var nextSend: CompletableFuture<WebSocket>? = null
    private var sending: CompletableFuture<WebSocket> = CompletableFuture.completedFuture(this)
    var requested = 0L
    var closeStatus: Int? = null
    var aborted = false

    override fun sendText(data: CharSequence, last: Boolean): CompletableFuture<WebSocket> {
        assertTrue(last)
        sent += data.toString()
        sending = nextSend ?: CompletableFuture.completedFuture(this)
        nextSend = null
        return sending
    }

    override fun sendClose(statusCode: Int, reason: String): CompletableFuture<WebSocket> {
        closeStatus = statusCode
        // Like the JDK, a close frame waits for the message before it.
        return sending.thenApply { this }
    }

    override fun request(n: Long) {
        requested += n
    }

    override fun abort() {
        aborted = true
        sending.completeExceptionally(IOException("Output closed"))
    }

    override fun sendBinary(data: ByteBuffer, last: Boolean): CompletableFuture<WebSocket> = error("Unexpected send")
    override fun sendPing(message: ByteBuffer): CompletableFuture<WebSocket> = error("Unexpected send")
    override fun sendPong(message: ByteBuffer): CompletableFuture<WebSocket> = error("Unexpected send")
    override fun getSubprotocol(): String = ""
    override fun isOutputClosed(): Boolean = aborted
    override fun isInputClosed(): Boolean = aborted
}

/** Records requests and answers one at a time. The last of several replies repeats, so an unexpected retry is counted. */
internal class SetupServer(private val answer: (Received) -> Reply) : AutoCloseable {
    constructor(vararg replies: Reply) : this(inOrder(replies.toMutableList()))

    class Reply(val status: Int, val body: String, val headers: Map<String, String> = emptyMap())
    class Received(val method: String, val uri: String, val headers: Map<String, String>, val body: String)

    val requests = CopyOnWriteArrayList<Received>()
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
        createContext("/") { exchange ->
            val received = Received(
                exchange.requestMethod,
                exchange.requestURI.toString(),
                exchange.requestHeaders.entries.associate { (name, values) -> name.lowercase() to values.single() },
                exchange.requestBody.readBytes().decodeToString(),
            )
            requests += received
            val reply = answer(received)
            reply.headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
            val body = reply.body.encodeToByteArray()
            exchange.sendResponseHeaders(reply.status, if (body.isEmpty()) -1 else body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        start()
    }
    val url = "http://127.0.0.1:${server.address.port}"

    override fun close() = server.stop(0)

    private companion object {
        fun inOrder(replies: MutableList<Reply>): (Received) -> Reply =
            { if (replies.size > 1) replies.removeAt(0) else replies.single() }
    }
}

/** Answers one WebSocket handshake at a time. The connection is dropped without a close frame when [script] returns. */
internal class HandshakeServer(private val script: Handshake.(attempt: Int) -> Unit) : AutoCloseable {
    val requests = CopyOnWriteArrayList<Handshake>()
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val url = "ws://127.0.0.1:${server.localPort}"
    val httpUrl = "http://127.0.0.1:${server.localPort}"

    init {
        thread(isDaemon = true) {
            while (true) {
                val socket = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                socket.use {
                    val handshake = Handshake(it)
                    requests += handshake
                    handshake.script(requests.size)
                }
            }
        }
    }

    override fun close() = server.close()
}

internal class Handshake(private val socket: Socket) {
    val uri: String
    val headers: Map<String, String>

    init {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) head.append(socket.getInputStream().read().toChar())
        val lines = head.trim().lines()
        uri = lines.first().split(' ')[1]
        headers = lines.drop(1).associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
    }

    fun accept() {
        val key = headers.getValue("sec-websocket-key") + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        val answer = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(key.encodeToByteArray()))
        write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $answer\r\n\r\n")
    }

    fun refuse(status: Int, body: String = "") = write(
        "HTTP/1.1 $status Refused\r\nConnection: close\r\nx-request-id: req_attach\r\nContent-Length: ${body.length}\r\n\r\n$body"
    )

    fun text(message: String) {
        val payload = message.encodeToByteArray()
        require(payload.size < 126)
        socket.getOutputStream().write(byteArrayOf(0x81.toByte(), payload.size.toByte()) + payload)
    }

    fun awaitDisconnect() {
        try {
            while (socket.getInputStream().read() != -1) Unit
        } catch (_: IOException) {
            // An aborted client can also reset the connection.
        }
    }

    private fun write(text: String) = socket.getOutputStream().write(text.encodeToByteArray())
}

/** Hands every request the same outcome. */
internal class StubHttpClient(private val outcome: CompletableFuture<HttpResponse<String>>) : HttpClient() {
    val requests = mutableListOf<HttpRequest>()

    @Suppress("UNCHECKED_CAST")
    override fun <T> sendAsync(
        request: HttpRequest,
        handler: HttpResponse.BodyHandler<T>,
    ): CompletableFuture<HttpResponse<T>> {
        requests += request
        return outcome as CompletableFuture<HttpResponse<T>>
    }

    override fun <T> sendAsync(
        request: HttpRequest,
        handler: HttpResponse.BodyHandler<T>,
        pushPromiseHandler: HttpResponse.PushPromiseHandler<T>?,
    ): CompletableFuture<HttpResponse<T>> = sendAsync(request, handler)

    override fun <T> send(request: HttpRequest, handler: HttpResponse.BodyHandler<T>): HttpResponse<T> =
        error("Unexpected blocking request")

    override fun cookieHandler(): Optional<CookieHandler> = Optional.empty()
    override fun connectTimeout(): Optional<Duration> = Optional.empty()
    override fun followRedirects(): Redirect = Redirect.NEVER
    override fun proxy(): Optional<ProxySelector> = Optional.empty()
    override fun sslContext(): SSLContext = SSLContext.getDefault()
    override fun sslParameters(): SSLParameters = SSLParameters()
    override fun authenticator(): Optional<Authenticator> = Optional.empty()
    override fun version(): Version = Version.HTTP_1_1
    override fun executor(): Optional<Executor> = Optional.empty()
}
