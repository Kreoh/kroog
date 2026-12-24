package ai.koog.prompt.executor.clients.openai

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.net.http.HttpClient
import java.net.http.HttpTimeoutException
import java.util.concurrent.CompletableFuture
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CodexLiveVoiceClientTest {
    private val offer = "v=0\r\noffer"
    private val answer = "v=0\r\nanswer"
    private val accepted = SetupServer.Reply(201, answer, mapOf("Location" to "/v1/live/rtc_123"))

    @Test
    fun testCreateSessionSendsAllSettings() = runTest {
        SetupServer(accepted).use { server ->
            val session = client(setup = server.url).createSession(
                offer,
                LiveVoiceOptions(
                    instructions = "Speak slowly",
                    openingInstructions = "Greet the user",
                    voice = "ambar",
                    model = "gpt-live-custom",
                    safetyIdentifier = "hash",
                    userContext = "We talk about food",
                ),
            )

            assertEquals("rtc_123", session.id)
            assertEquals(answer, session.sdpAnswer)
            val request = server.requests.single()
            assertEquals("POST", request.method)
            assertEquals("/realtime/calls?intent=quicksilver&architecture=avas", request.uri)
            assertEquals("application/json", request.headers["content-type"])
            assertIdentity(request.headers, "token-1")
            assertEquals(
                json(
                    """
                    {"sdp":"v=0\r\noffer","session":{
                      "model":"gpt-live-custom",
                      "instructions":"Speak slowly",
                      "audio":{"output":{"voice":"ambar"}},
                      "delegation":{"type":"client","ack_filler":false},
                      "initial_items":[
                        {"type":"message","role":"developer","content":[{"type":"input_text","text":"Speak slowly"}]},
                        {"type":"message","role":"user","content":[{"type":"input_text","text":"We talk about food"}]},
                        {"type":"message","role":"developer","content":[{"type":"input_text","text":"Greet the user"}]}]}}
                    """
                ),
                json(request.body),
            )
        }
    }

    @Test
    fun testCreateSessionOmitsUnsetOptions() = runTest {
        SetupServer(accepted).use { server ->
            client(setup = server.url).createSession(offer)
            assertEquals(
                json("""{"sdp":"v=0\r\noffer","session":{"instructions":"","delegation":{"type":"client","ack_filler":false}}}"""),
                json(server.requests.single().body),
            )
        }
    }

    @Test
    fun testInvalidInputIsRejectedBeforeLoadingCredentials() = runTest {
        val client = client(credentials = { error("Credentials were loaded") })
        assertFailsWith<IllegalArgumentException> { client.createSession(" ") }
        assertFailsWith<IllegalArgumentException> { client.connect("rtc_1/2") }
    }

    @Test
    fun testCallIdComesFromLocation() = runTest {
        val uuid = "0f8fad5b-d9cb-469f-a165-70867728950e"
        val locations = mapOf(
            "https://api.openai.com/v1/realtime/calls/calls/rtc_123?token=rtc_other/rtc_query" to "rtc_123",
            "/v1/live/$uuid" to uuid,
            "/v1/live/rtc_123/details" to "rtc_123",
        )
        for ((location, id) in locations) {
            SetupServer(SetupServer.Reply(201, answer, mapOf("Location" to location))).use { server ->
                assertEquals(id, client(setup = server.url).createSession(offer).id)
            }
        }
    }

    @Test
    fun testMalformedSetupFails() = runTest {
        val replies = listOf(
            SetupServer.Reply(201, answer),
            SetupServer.Reply(201, answer, mapOf("Location" to "/v1/live/calls")),
            SetupServer.Reply(201, answer, mapOf("Location" to "/v1/live/rtc_1%2F2")),
            SetupServer.Reply(201, "provider text", mapOf("Location" to "/v1/live/rtc_123")),
        )
        for (reply in replies) {
            SetupServer(reply).use { server ->
                val failure = assertFailsWith<CodexTransportException> { client(setup = server.url).createSession(offer) }
                assertHides(failure, "provider text")
            }
        }
    }

    @Test
    fun testRefusedSetupIsSanitisedAndNotRepeated() = runTest {
        for (status in listOf(404, 503)) {
            SetupServer(SetupServer.Reply(status, "provider text")).use { server ->
                val failure = assertFailsWith<CodexTransportException> { client(setup = server.url).createSession(offer) }
                assertEquals("Codex voice request failed (HTTP $status)", failure.message)
                assertHides(failure, "provider text", "token-1", "account-1")
                assertEquals(1, server.requests.size)
            }
        }
    }

    @Test
    fun testTimedOutSetupIsNotRepeated() = runTest {
        val http = StubHttpClient(CompletableFuture.failedFuture(HttpTimeoutException("transport text")))
        val failure = assertFailsWith<CodexTransportException> {
            client(setup = "http://unused.invalid", http = http).createSession(offer)
        }
        assertHides(failure, "transport text")
        assertEquals(1, http.requests.size)
    }

    @Test
    fun testSetupRetriesOnceWithRenewedToken() = runTest {
        SetupServer(SetupServer.Reply(401, "provider text"), accepted).use { server ->
            assertEquals("rtc_123", client(renewing(), setup = server.url).createSession(offer).id)
            assertEquals(2, server.requests.size)
            assertIdentity(server.requests[0].headers, "token-1")
            assertIdentity(server.requests[1].headers, "token-2")
            assertEquals(server.requests[0].body, server.requests[1].body)
        }
        SetupServer(SetupServer.Reply(401, "provider text")).use { server ->
            val failure = assertFailsWith<CodexAuthenticationException> {
                client(renewing(), setup = server.url).createSession(offer)
            }
            assertHides(failure, "provider text", "token-1", "token-2", "account-1")
            assertEquals(2, server.requests.size)
        }
    }

    @Test
    fun testSetupDoesNotRepeatRejectedToken() = runTest {
        for (status in listOf(401, 403)) {
            SetupServer(SetupServer.Reply(status, "provider text")).use { server ->
                val failure = assertFailsWith<CodexAuthenticationException> {
                    client(setup = server.url).createSession(offer)
                }
                assertHides(failure, "provider text", "token-1", "account-1")
                assertEquals(1, server.requests.size)
            }
        }
    }

    @Test
    fun testConnectRetriesOnceWithRenewedToken() = runTest {
        HandshakeServer { attempt ->
            if (attempt == 1) {
                refuse(401, "provider text")
            } else {
                accept()
                text("""{"type":"session.closed"}""")
                awaitDisconnect()
            }
        }.use { server ->
            client(renewing(), attach = server.url).connect("rtc_123").use { call ->
                assertEquals(listOf<LiveVoiceEvent>(LiveVoiceEvent.Ended(null, null)), call.events.toList())
            }
            assertEquals(listOf("/v1/live/rtc_123", "/v1/live/rtc_123"), server.requests.map { it.uri })
            assertIdentity(server.requests[0].headers, "token-1")
            assertIdentity(server.requests[1].headers, "token-2")
        }
    }

    @Test
    fun testConnectDoesNotRepeatRejectedToken() = runTest {
        HandshakeServer { refuse(401, "provider text") }.use { server ->
            val failure = assertFailsWith<CodexAuthenticationException> { client(attach = server.url).connect("rtc_123") }
            assertHides(failure, "provider text", "token-1", "account-1")
            assertEquals(1, server.requests.size)
        }
    }

    @Test
    fun testConnectRetriesWhileCallStarts() = runTest {
        HandshakeServer { refuse(404, "provider text") }.use { server ->
            val failure = assertFailsWith<CodexTransportException> { client(attach = server.url).connect("rtc_123") }
            assertEquals("Codex voice request failed (HTTP 404)", failure.message)
            assertHides(failure, "provider text", "token-1", "account-1")
            assertEquals(4, server.requests.size)
            assertEquals(1200, currentTime)
        }
    }

    @Test
    fun testTranscriptKeepsPlaceAndItem() = runTest {
        val call = FakeCall(CodexLiveVoiceProtocol())
        call.receive("""{"type":"output_transcript.added","start_ms":400,"end_ms":600,"item":{"id":"item-2","text":"Buenos"}}""")
        call.receive("""{"type":"input_transcript.added","start_ms":0,"end_ms":200,"item":{"id":"item-1","text":"Hola"}}""")
        call.connection.close()
        assertEquals(
            listOf(
                LiveVoiceEvent.AssistantTranscript("Buenos", 400, 600, "item-2"),
                LiveVoiceEvent.UserTranscript("Hola", 0, 200, "item-1"),
            ),
            call.connection.events.toList(),
        )
    }

    @Test
    fun testInstructionIsSentAsContext() = runTest {
        val call = FakeCall(CodexLiveVoiceProtocol())
        call.connection.instruct("Say that again more simply.")
        assertEquals(
            json("""{"type":"session.context.append","content":[{"type":"input_text","text":"Say that again more simply."}]}"""),
            json(call.socket.sent.single()),
        )
    }

    @Test
    fun testFinalTranscriptAddsOnlyMissingEnd() = runTest {
        val call = FakeCall(CodexLiveVoiceProtocol())
        call.receive(user("Hola"))
        call.receive(voice("Buenos"))
        call.receive(user(" Ana"))
        call.receive(voice(" días"))
        call.receive(done("user", "Hola Ana"))
        call.receive(done("assistant", "Buenos días, Ana."))
        call.receive(done("user", "Sin fragmentos"))
        call.receive(voice("Vale"))
        call.receive(done("assistant", "Bueno"))
        call.receive(user("Otra"))
        call.receive(done("user", "Otra vez"))
        call.connection.close()

        assertEquals(
            listOf(
                LiveVoiceEvent.UserTranscript("Hola"),
                LiveVoiceEvent.AssistantTranscript("Buenos"),
                LiveVoiceEvent.UserTranscript(" Ana"),
                LiveVoiceEvent.AssistantTranscript(" días"),
                LiveVoiceEvent.UserTranscript("", endsTurn = true),
                LiveVoiceEvent.AssistantTranscript(", Ana.", endsTurn = true),
                LiveVoiceEvent.UserTranscript("Sin fragmentos", endsTurn = true),
                LiveVoiceEvent.AssistantTranscript("Vale"),
                LiveVoiceEvent.AssistantTranscript("", endsTurn = true),
                LiveVoiceEvent.UserTranscript("Otra"),
                LiveVoiceEvent.UserTranscript(" vez", endsTurn = true),
            ),
            call.connection.events.toList(),
        )
    }

    private fun user(text: String) = """{"type":"input_transcript.added","item":{"text":"$text"}}"""

    private fun voice(text: String) = """{"type":"output_transcript.added","item":{"text":"$text"}}"""

    private fun done(role: String, text: String) =
        """{"type":"turn.done","turn":{"role":"$role","transcript":"$text"}}"""

    private fun client(
        credentials: CodexCredentialSource = CodexCredentialSource { CodexCredentials("token-1", "account-1") },
        setup: String = "http://unused.invalid",
        attach: String = "ws://unused.invalid",
        http: HttpClient = liveVoiceHttpClient(),
    ) = CodexLiveVoiceClient(credentials, http, setup, attach)

    private fun renewing(): CodexCredentialSource {
        var loads = 0
        return CodexCredentialSource { CodexCredentials("token-${++loads}", "account-1") }
    }

    private fun assertIdentity(headers: Map<String, String>, token: String) {
        val expected = mapOf(
            "authorization" to "Bearer $token",
            "chatgpt-account-id" to "account-1",
            "originator" to "codex_cli_rs",
            "user-agent" to "codex_cli_rs/0.0.0 kroog",
            "openai-alpha" to "quicksilver=v2",
        )
        assertEquals(expected, headers.filterKeys(expected::containsKey))
    }
}
