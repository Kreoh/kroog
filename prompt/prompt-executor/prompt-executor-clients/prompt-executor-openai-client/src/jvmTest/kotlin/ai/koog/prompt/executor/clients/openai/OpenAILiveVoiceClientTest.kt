package ai.koog.prompt.executor.clients.openai

import ai.koog.http.client.KoogHttpClientException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class OpenAILiveVoiceClientTest {
    private val offer = "v=0\r\noffer"
    private val accepted = SetupServer.Reply(
        201,
        """{"session":{"id":"live_123"},"transport":{"type":"webrtc","sdp":"v=0\r\nanswer"}}""",
    )

    @Test
    fun testCreateSessionSendsAllSettings() = runTest {
        SetupServer(accepted).use { server ->
            val session = OpenAILiveVoiceClient("test-key", baseUrl = "${server.url}/").createSession(
                offer,
                LiveVoiceOptions(
                    instructions = "Speak slowly",
                    openingInstructions = "Greet the user",
                    voice = "senda",
                    model = "gpt-live-custom",
                    safetyIdentifier = "hash",
                    userContext = "We talk about food",
                ),
            )

            assertEquals("live_123", session.id)
            assertEquals("v=0\r\nanswer", session.sdpAnswer)
            val request = server.requests.single()
            assertEquals("POST", request.method)
            assertEquals("/v1/live/sessions", request.uri)
            assertEquals("Bearer test-key", request.headers["authorization"])
            assertEquals("application/json", request.headers["content-type"])
            assertEquals(
                json(
                    """
                    {"session":{
                       "model":"gpt-live-custom",
                       "instructions":"Speak slowly",
                       "input":[{"type":"message","role":"user","content":[{"type":"input_text","text":"We talk about food"}]},
                                {"type":"message","role":"developer","content":[{"type":"input_text","text":"Greet the user"}]}],
                       "audio":{"output":{"voice":"senda"}},
                       "safety_identifier":"hash",
                       "client":{"data_channel":{"allowed_client_events":["session.close","session.input_audio.mute","session.input_audio.unmute"]}}},
                     "transport":{"type":"webrtc","sdp":"v=0\r\noffer"}}
                    """
                ),
                json(request.body),
            )
        }
    }

    @Test
    fun testCreateSessionOmitsUnsetOptions() = runTest {
        SetupServer(accepted).use { server ->
            OpenAILiveVoiceClient("test-key", baseUrl = server.url).createSession(offer)
            assertEquals(
                json(
                    """
                    {"session":{
                       "model":"gpt-live-1.2",
                       "client":{"data_channel":{"allowed_client_events":["session.close","session.input_audio.mute","session.input_audio.unmute"]}}},
                     "transport":{"type":"webrtc","sdp":"v=0\r\noffer"}}
                    """
                ),
                json(server.requests.single().body),
            )
        }
    }

    @Test
    fun testInvalidKeyIsRejectedWithoutQuotingIt() {
        for (key in listOf("secret-key\n", "secret-key\u2028")) {
            assertHides(assertFailsWith<IllegalArgumentException> { OpenAILiveVoiceClient(key) }, "secret-key")
        }
        assertFailsWith<IllegalArgumentException> { OpenAILiveVoiceClient("") }
    }

    @Test
    fun testRefusedSetupKeepsDetailsAndIsNotRepeated() = runTest {
        for (status in listOf(401, 404, 503)) {
            SetupServer(SetupServer.Reply(status, "provider details", mapOf("x-request-id" to "req_1"))).use { server ->
                val failure = assertFailsWith<KoogHttpClientException> {
                    OpenAILiveVoiceClient("test-key", baseUrl = server.url).createSession(offer)
                }
                assertEquals(status, failure.statusCode)
                assertEquals("provider details", failure.errorBody)
                assertEquals("req_1", failure.requestId)
                assertEquals(1, server.requests.size)
            }
        }
    }

    @Test
    fun testTimedOutSetupIsNotRepeated() = runTest {
        val http = StubHttpClient(CompletableFuture.failedFuture(HttpTimeoutException("request timed out")))
        val failure = assertFailsWith<KoogHttpClientException> {
            OpenAILiveVoiceClient("test-key", http).createSession(offer)
        }
        assertIs<HttpTimeoutException>(failure.cause)
        assertEquals(1, http.requests.size)
    }

    @Test
    fun testCancellingSetupCancelsRequest() = runTest {
        val response = CompletableFuture<HttpResponse<String>>()
        val client = OpenAILiveVoiceClient("test-key", StubHttpClient(response))
        launch(start = CoroutineStart.UNDISPATCHED) { client.createSession(offer) }.cancelAndJoin()
        assertTrue(response.isCancelled)
    }

    @Test
    fun testMalformedSetupFails() = runTest {
        val bodies = listOf(
            "not JSON",
            """{"transport":{"sdp":"v=0"}}""",
            """{"session":{"id":"live/123"},"transport":{"sdp":"v=0"}}""",
            """{"session":{"id":"live_123"}}""",
            """{"session":{"id":"live_123"},"transport":{"sdp":"no answer"}}""",
        )
        for (body in bodies) {
            SetupServer(SetupServer.Reply(201, body)).use { server ->
                assertFailsWith<IllegalStateException> {
                    OpenAILiveVoiceClient("test-key", baseUrl = server.url).createSession(offer)
                }
            }
        }
    }

    @Test
    fun testInvalidInputIsNotSent() = runTest {
        SetupServer(accepted).use { server ->
            val client = OpenAILiveVoiceClient("test-key", baseUrl = server.url)
            assertFailsWith<IllegalArgumentException> { client.createSession(" ") }
            assertFailsWith<IllegalArgumentException> { client.connect("live_1/attach") }
            assertFailsWith<IllegalArgumentException> { client.connect("") }
            assertEquals(0, server.requests.size)
        }
    }

    @Test
    fun testConnectUsesAttachAddressAndKey() = runTest {
        HandshakeServer {
            accept()
            text("""{"type":"session.closed","reason":"expired"}""")
            awaitDisconnect()
        }.use { server ->
            OpenAILiveVoiceClient("test-key", baseUrl = server.httpUrl).connect("live_123").use { call ->
                assertEquals(listOf<LiveVoiceEvent>(LiveVoiceEvent.Ended("expired", null)), call.events.toList())
            }
            val request = server.requests.single()
            assertEquals("/v1/live/sessions/live_123/attach", request.uri)
            assertEquals("Bearer test-key", request.headers["authorization"])
        }
    }

    @Test
    fun testConnectRetriesWhileCallStarts() = runTest {
        val times = CopyOnWriteArrayList<Long>()
        HandshakeServer { attempt ->
            times += currentTime
            refuse(if (attempt % 2 == 0) 503 else 404, "attempt $attempt")
        }.use { server ->
            val failure = assertFailsWith<KoogHttpClientException> {
                OpenAILiveVoiceClient("test-key", baseUrl = server.httpUrl).connect("live_123")
            }
            assertEquals(503, failure.statusCode)
            assertEquals("attempt 4", failure.errorBody)
            assertEquals(listOf(0L, 100L, 400L, 1200L), times)
        }
    }

    @Test
    fun testConnectSucceedsAfterRefusal() = runTest {
        HandshakeServer { attempt ->
            if (attempt == 1) {
                refuse(404)
            } else {
                accept()
                awaitDisconnect()
            }
        }.use { server ->
            OpenAILiveVoiceClient("test-key", baseUrl = server.httpUrl).connect("live_123").close()
            assertEquals(2, server.requests.size)
            assertEquals(100, currentTime)
        }
    }

    @Test
    fun testOtherAttachmentRefusalsAreNotRepeated() = runTest {
        for (status in listOf(401, 403, 500)) {
            HandshakeServer { refuse(status, "provider details") }.use { server ->
                val failure = assertFailsWith<KoogHttpClientException> {
                    OpenAILiveVoiceClient("test-key", baseUrl = server.httpUrl).connect("live_123")
                }
                assertEquals(status, failure.statusCode)
                assertEquals("provider details", failure.errorBody)
                assertEquals("req_attach", failure.requestId)
                assertEquals(1, server.requests.size)
            }
        }
    }
}
