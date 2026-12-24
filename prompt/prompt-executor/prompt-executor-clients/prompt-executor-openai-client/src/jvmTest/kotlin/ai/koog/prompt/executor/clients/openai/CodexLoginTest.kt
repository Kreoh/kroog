package ai.koog.prompt.executor.clients.openai

import ai.koog.prompt.executor.clients.openai.CodexAuthenticationException.Reason
import ai.koog.utils.time.KoogClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.net.http.HttpClient
import java.net.http.HttpTimeoutException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class CodexLoginTest {
    private val codeAnswer = reply("""{"device_auth_id":"device-secret","user_code":"CODE-SECRET","interval":"5"}""")
    private val authorised = reply("""{"authorization_code":"auth+secret","code_challenge":"c","code_verifier":"verifier-secret"}""")
    private val pending = reply("{}", 403)

    @Test
    fun testCodeSignsIn() = runTest {
        val polls = CopyOnWriteArrayList<Long>()
        SetupServer { request ->
            when (request.uri) {
                "/api/accounts/deviceauth/usercode" -> codeAnswer
                "/api/accounts/deviceauth/token" -> {
                    polls += currentTime
                    when (polls.size) {
                        1 -> pending
                        2 -> reply("{}", 404)
                        else -> authorised
                    }
                }
                "/oauth/token" -> reply(tokens(1))
                else -> error(request.uri)
            }
        }.use { server ->
            val client = client(server)
            val code = client.requestDeviceCode()
            assertEquals("${server.url}/codex/device", code.verificationUrl)
            assertEquals("CODE-SECRET", code.userCode)
            assertEquals(Instant.fromEpochSeconds(900), code.expiresAt)

            val login = client.awaitLogin(code)

            assertEquals(listOf(0L, 5_000L, 10_000L), polls)
            assertEquals(login(1).accessToken, login.accessToken)
            assertEquals("refresh-1", login.refreshToken)
            assertEquals("account-1", login.accountId)
            assertEquals("person@example.com", login.email)
            assertEquals("plus", login.plan)
            assertEquals(Instant.fromEpochSeconds(3_600), login.expiresAt)

            assertEquals(json("""{"client_id":"app_EMoamEEZ73f0CkXaXp7hrann"}"""), json(server.requests.first().body))
            assertEquals(
                json("""{"device_auth_id":"device-secret","user_code":"CODE-SECRET"}"""),
                json(server.requests[1].body),
            )
            val exchange = server.requests.last()
            assertEquals("application/x-www-form-urlencoded", exchange.headers["content-type"])
            assertEquals("codex_cli_rs", exchange.headers["originator"])
            assertEquals("codex_cli_rs/0.0.0 kroog", exchange.headers["user-agent"])
            assertEquals(
                "grant_type=authorization_code&client_id=app_EMoamEEZ73f0CkXaXp7hrann&code=auth%2Bsecret" +
                    "&redirect_uri=http%3A%2F%2F127.0.0.1%3A${server.url.substringAfterLast(':')}%2Fdeviceauth%2Fcallback" +
                    "&code_verifier=verifier-secret",
                exchange.body,
            )
            for (text in listOf(code.toString(), login.toString())) {
                listOf("SECRET", "secret", "refresh-1", "person@example.com", login.accessToken).forEach { assertFalse(it in text) }
            }
        }
    }

    @Test
    fun testCodeRequestFailures() = runTest {
        SetupServer(reply("provider text", 404)).use { server ->
            val failure = assertFailsWith<CodexAuthenticationException> { client(server).requestDeviceCode() }
            assertEquals(Reason.DEVICE_CODE_UNAVAILABLE, failure.reason)
            assertHides(failure, "provider text")
        }
        for (answer in listOf(reply("provider text", 500), reply("provider text"), reply("{}"))) {
            SetupServer(answer).use { server ->
                assertHides(assertFailsWith<CodexTransportException> { client(server).requestDeviceCode() }, "provider text")
            }
        }
    }

    @Test
    fun testUnusedCodeExpires() = runTest {
        val slowCode = reply("""{"device_auth_id":"device-secret","user_code":"CODE-SECRET","interval":"400"}""")
        SetupServer { if (it.uri.endsWith("usercode")) slowCode else pending }.use { server ->
            val client = client(server)
            val code = client.requestDeviceCode()
            val failure = assertFailsWith<CodexAuthenticationException> { client.awaitLogin(code) }
            assertEquals(Reason.DEVICE_CODE_EXPIRED, failure.reason)
            assertHides(failure, "device-secret", "CODE-SECRET")
            assertEquals(15.minutes.inWholeMilliseconds, currentTime)
        }
    }

    @Test
    fun testRefusedSignIn() = runTest {
        val refusal = reply("provider text", 400)
        for (answers in listOf(arrayOf(codeAnswer, refusal), arrayOf(codeAnswer, authorised, refusal))) {
            SetupServer(*answers).use { server ->
                val client = client(server)
                val code = client.requestDeviceCode()
                val failure = assertFailsWith<CodexAuthenticationException> { client.awaitLogin(code) }
                assertEquals(Reason.SIGN_IN_REFUSED, failure.reason)
                assertHides(failure, "provider text", "device-secret", "CODE-SECRET", "auth+secret", "verifier-secret")
            }
        }
    }

    @Test
    fun testWaitingCanContinueAfterPassingFailure() = runTest {
        SetupServer(codeAnswer, reply("provider text", 503), authorised, reply(tokens(1))).use { server ->
            val client = client(server)
            val code = client.requestDeviceCode()
            assertHides(assertFailsWith<CodexTransportException> { client.awaitLogin(code) }, "provider text")
            assertEquals("refresh-1", client.awaitLogin(code).refreshToken)
        }
    }

    @Test
    fun testUnreachableProvider() = runTest {
        val http = StubHttpClient(CompletableFuture.failedFuture(HttpTimeoutException("transport text")))
        val client = CodexLoginClient(http, KoogClock.System)
        assertHides(assertFailsWith<CodexTransportException> { client.requestDeviceCode() }, "transport text")
    }

    @Test
    fun testCancellingStopsWaiting() = runTest {
        val asked = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        SetupServer { request ->
            when {
                request.uri.endsWith("usercode") -> codeAnswer
                currentTime == 0L -> pending
                else -> {
                    asked.complete(Unit)
                    release.await()
                    authorised
                }
            }
        }.use { server ->
            val client = client(server)
            val code = client.requestDeviceCode()
            val waiting = launch { client.awaitLogin(code) }
            asked.await()
            waiting.cancelAndJoin()
            release.countDown()
            assertTrue(waiting.isCancelled)
            assertFalse(server.requests.any { it.uri == "/oauth/token" })
        }
    }

    @Test
    fun testCallersRenewOnceAheadOfExpiry() = runTest {
        val asked = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        SetupServer {
            asked.complete(Unit)
            release.await()
            reply(tokens(2))
        }.use { server ->
            val store = MemoryStore(login(1))
            val source = CodexLoginSource(store, client(server))
            assertEquals(login(1).accessToken, source.load().accessToken)
            assertEquals(0, server.requests.size)

            delay(55.minutes)
            val first = async(start = CoroutineStart.UNDISPATCHED) { source.load() }
            asked.await()
            val loads = store.loads
            val second = async(start = CoroutineStart.UNDISPATCHED) { source.load() }
            assertEquals(loads + 1, store.loads) // The second caller also found the login due and now waits.
            release.countDown()

            assertEquals(List(2) { login(2).accessToken }, awaitAll(first, second).map { it.accessToken })
            assertEquals("refresh-2", store.login?.refreshToken)
            assertEquals("account-1", store.login?.accountId)
            val request = server.requests.single()
            assertEquals("/oauth/token", request.uri)
            assertEquals(
                json(
                    """
                    {"client_id":"app_EMoamEEZ73f0CkXaXp7hrann","grant_type":"refresh_token",
                     "refresh_token":"refresh-1","refresh_reason":"proactive_expiry"}
                    """
                ),
                json(request.body),
            )
        }
    }

    @Test
    fun testRejectedTokenIsRenewedAndStoredBeforeUse() = runTest {
        val store = MemoryStore(login(1))
        val storedWhenUsed = CopyOnWriteArrayList<String?>()
        SetupServer { request ->
            when {
                request.uri == "/oauth/token" -> reply("""{"access_token":"${login(2).accessToken}","refresh_token":"refresh-2"}""")
                request.headers["authorization"] == "Bearer ${login(1).accessToken}" -> reply("provider text", 401)
                else -> {
                    storedWhenUsed += store.login?.refreshToken
                    reply("""{"plan_type":"plus"}""")
                }
            }
        }.use { server ->
            val client = client(server)
            client.usage(CodexLoginSource(store, client))
            assertEquals(listOf<String?>("refresh-2"), storedWhenUsed)
            assertEquals(login(1).idToken, store.login?.idToken)
            assertEquals(json("""{"r":"unauthorized_recovery"}""")["r"], json(server.requests[1].body)["refresh_reason"])
        }
    }

    @Test
    fun testTokenRenewedByAnotherRequestIsNotRenewedAgain() = runTest {
        SetupServer(reply(tokens(3))).use { server ->
            val source = CodexLoginSource(MemoryStore(login(2)), client(server))
            assertEquals(login(2).accessToken, source.renew(login(1).credentials).accessToken)
            assertEquals(0, server.requests.size)
        }
    }

    @Test
    fun testCancelledCallerDoesNotLoseRenewal() = runTest {
        val asked = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        SetupServer {
            asked.complete(Unit)
            release.await()
            reply(tokens(2))
        }.use { server ->
            val store = MemoryStore(login(1))
            val caller = launch { CodexLoginSource(store, client(server)).renew(login(1).credentials) }
            asked.await()
            caller.cancel()
            release.countDown()
            caller.join()
            assertEquals("refresh-2", store.login?.refreshToken)
        }
    }

    @Test
    fun testUnstoredRenewalIsStoredBeforeNextUse() = runTest {
        SetupServer(reply(tokens(2))).use { server ->
            val store = MemoryStore(login(1), failures = 1)
            val source = CodexLoginSource(store, client(server))
            assertEquals("disk full", assertFailsWith<IllegalStateException> { source.renew(login(1).credentials) }.message)
            assertEquals("refresh-1", store.login?.refreshToken)

            assertEquals(login(2).accessToken, source.load().accessToken)
            assertEquals("refresh-2", store.login?.refreshToken)
            assertEquals(1, server.requests.size)
        }
    }

    @Test
    fun testNewSignInReplacesUnstoredRenewal() = runTest {
        SetupServer(reply(tokens(2))).use { server ->
            val store = MemoryStore(login(1), failures = 1)
            val source = CodexLoginSource(store, client(server))
            assertFailsWith<IllegalStateException> { source.renew(login(1).credentials) }
            store.login = login(5)
            assertEquals(login(5).accessToken, source.load().accessToken)
            assertEquals("refresh-5", store.login?.refreshToken)
        }
    }

    @Test
    fun testEndedLoginNeedsSignIn() = runTest {
        val answers = mapOf(
            reply("""{"error":{"code":"refresh_token_expired","message":"provider text"}}""", 401) to Reason.LOGIN_EXPIRED,
            reply("""{"error":"refresh_token_reused"}""", 400) to Reason.LOGIN_ALREADY_USED,
            reply("""{"code":"REFRESH_TOKEN_INVALIDATED"}""", 403) to Reason.LOGIN_REVOKED,
            reply("""{"error":"invalid_grant","error_description":"provider text"}""", 400) to Reason.OTHER,
            reply("provider text", 401) to Reason.OTHER,
        )
        for ((answer, reason) in answers) {
            SetupServer(answer).use { server ->
                val store = MemoryStore(login(1))
                val failure = assertFailsWith<CodexAuthenticationException> {
                    CodexLoginSource(store, client(server)).renew(login(1).credentials)
                }
                assertEquals(reason, failure.reason)
                assertHides(failure, "provider text", "refresh-1", login(1).accessToken, "person@example.com")
                assertEquals("refresh-1", store.login?.refreshToken)
            }
        }
    }

    @Test
    fun testLoginRenewedElsewhereIsUsedAfterRefusal() = runTest {
        val store = MemoryStore(login(1))
        SetupServer {
            store.login = login(2)
            reply("""{"error":"refresh_token_reused"}""", 401)
        }.use { server ->
            val source = CodexLoginSource(store, client(server))
            assertEquals(login(2).accessToken, source.renew(login(1).credentials).accessToken)
        }
    }

    @Test
    fun testPassingFailureKeepsLogin() = runTest {
        val unavailable = reply("provider text", 503)
        SetupServer(unavailable, unavailable, reply(tokens(2))).use { server ->
            val store = MemoryStore(login(1))
            val source = CodexLoginSource(store, client(server))
            delay(55.minutes)
            assertEquals(login(1).accessToken, source.load().accessToken)
            delay(5.minutes)
            assertHides(assertFailsWith<CodexTransportException> { source.load() }, "provider text", "refresh-1")
            assertEquals("refresh-1", store.login?.refreshToken)
            assertEquals(login(2).accessToken, source.load().accessToken)
        }
    }

    @Test
    fun testSignOutRemovesLoginEvenWithoutConfirmation() = runTest {
        for ((status, confirmed) in mapOf(200 to true, 500 to false)) {
            SetupServer(reply("", status)).use { server ->
                val store = MemoryStore(login(1))
                val source = CodexLoginSource(store, client(server))
                assertEquals(confirmed, source.signOut())
                assertNull(store.login)
                assertEquals("/oauth/revoke", server.requests.single().uri)
                assertEquals(
                    json("""{"token":"refresh-1","token_type_hint":"refresh_token","client_id":"app_EMoamEEZ73f0CkXaXp7hrann"}"""),
                    json(server.requests.single().body),
                )
                assertEquals(Reason.SIGNED_OUT, assertFailsWith<CodexAuthenticationException> { source.load() }.reason)
                assertFalse(source.signOut())
                assertEquals(1, server.requests.size)
            }
        }
    }

    @Test
    fun testUsage() = runTest {
        val source = CodexCredentialSource { login(1).credentials }
        val full = reply(
            """
            {"plan_type":"plus","rate_limit":{"allowed":false,"limit_reached":true,
             "primary_window":{"used_percent":100,"limit_window_seconds":18000,"reset_after_seconds":60,"reset_at":1700000000},
             "secondary_window":{"used_percent":42,"limit_window_seconds":604800,"reset_after_seconds":60,"reset_at":1700500000}}}
            """
        )
        val credits = reply("""{"plan_type":"business","rate_limit":null,"rate_limit_reached_type":{"type":"workspace_owner_credits_depleted"}}""")
        val unlimited = reply("""{"plan_type":"pro","rate_limit":{"allowed":true,"limit_reached":false,"primary_window":null}}""")
        SetupServer(full, credits, unlimited, reply("""{"rate_limit":{"primary_window":{}}}"""), reply("provider text", 403)).use { server ->
            val client = client(server)
            assertEquals(
                CodexUsage(
                    "plus",
                    true,
                    listOf(
                        CodexUsageWindow(100.0, 5.hours, Instant.fromEpochSeconds(1_700_000_000)),
                        CodexUsageWindow(42.0, 7.days, Instant.fromEpochSeconds(1_700_500_000)),
                    ),
                ),
                client.usage(source),
            )
            assertEquals("/wham/usage", server.requests.single().uri)
            assertEquals("account-1", server.requests.single().headers["chatgpt-account-id"])
            assertEquals(CodexUsage("business", true, emptyList()), client.usage(source))
            assertEquals(CodexUsage("pro", false, emptyList()), client.usage(source))
            assertFailsWith<CodexTransportException> { client.usage(source) }
            assertHides(assertFailsWith<CodexAuthenticationException> { client.usage(source) }, "provider text")
        }
    }

    @Test
    fun testTokensDoNotFollowRedirects() = runTest {
        SetupServer(reply(tokens(2))).use { other ->
            SetupServer(SetupServer.Reply(307, "", mapOf("Location" to "${other.url}/oauth/token"))).use { server ->
                val source = CodexLoginSource(MemoryStore(login(1)), client(server))
                assertFailsWith<CodexTransportException> { source.renew(login(1).credentials) }
                assertEquals(0, other.requests.size)
            }
        }
        val following = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
        assertFailsWith<IllegalArgumentException> { CodexLoginClient(following) }
    }

    @Test
    fun testOversizedAnswerFails() = runTest {
        SetupServer(reply(tokens(2) + " ".repeat(1_048_576))).use { server ->
            val store = MemoryStore(login(1))
            assertFailsWith<CodexTransportException> { CodexLoginSource(store, client(server)).renew(login(1).credentials) }
            assertEquals("refresh-1", store.login?.refreshToken)
        }
    }

    @Test
    fun testFileKeepsUnknownFieldsAndIsPrivate(@TempDir folder: Path) = runTest {
        val path = folder.resolve("auth.json")
        val before = login(1)
        Files.writeString(
            path,
            """
            {"auth_mode":"chatgpt","OPENAI_API_KEY":null,"future":{"kept":[1]},"last_refresh":"2020-01-01T00:00:00Z",
             "tokens":{"id_token":"${before.idToken}","access_token":"${before.accessToken}","refresh_token":"refresh-1",
              "account_id":"account-1","login_owner_id":"owner"}}
            """
        )
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-r--r--"))
        val store = CodexAuthFileStore(path) { Instant.fromEpochSeconds(1_700_000_000) }
        assertEquals("refresh-1", store.load()?.refreshToken)

        store.replace(login(2))

        assertEquals(
            json(
                """
                {"auth_mode":"chatgpt","OPENAI_API_KEY":null,"future":{"kept":[1]},"last_refresh":"2023-11-14T22:13:20Z",
                 "tokens":{"id_token":"${login(2).idToken}","access_token":"${login(2).accessToken}","refresh_token":"refresh-2",
                  "account_id":"account-1","login_owner_id":"owner"}}
                """
            ),
            json(Files.readString(path)),
        )
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(path)))
        assertEquals(listOf(path), Files.list(folder).use { it.toList() })

        store.replace(login(3, account = "account-2"))
        assertFalse("login_owner_id" in Files.readString(path))
        assertEquals("account-2", store.load()?.accountId)

        store.replace(null)
        assertNull(store.load())
        assertEquals(json("""{"OPENAI_API_KEY":null,"future":{"kept":[1]}}"""), json(Files.readString(path)))
    }

    @Test
    fun testFileCanBeCreatedAndRepaired(@TempDir folder: Path) = runTest {
        val path = folder.resolve("auth.json")
        val store = CodexAuthFileStore(path)
        assertNull(store.load())
        store.replace(null)
        assertFalse(Files.exists(path))
        store.replace(login(1))
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(path)))
        assertEquals(login(1).accessToken, CodexAuthFileStore(path).load()?.accessToken)

        for (text in listOf("secret-token malformed", """{"tokens":{"refresh_token":"secret-token"}}""")) {
            Files.writeString(path, text)
            assertHides(assertFailsWith<CodexAuthenticationException> { store.load() }, "secret-token")
            store.replace(login(2))
            assertEquals("refresh-2", store.load()?.refreshToken)
        }
    }

    @Test
    fun testFailedReplacementKeepsFile(@TempDir folder: Path) = runTest {
        val target = folder.resolve("auth.json")
        val store = CodexAuthFileStore(target)
        store.replace(login(1))
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("r-x------"))
        try {
            assertHides(assertFailsWith<IOException> { store.replace(login(2)) }, "refresh-2", login(2).accessToken)
        } finally {
            Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"))
        }
        assertEquals("refresh-1", store.load()?.refreshToken)
    }

    private fun TestScope.client(server: SetupServer) =
        CodexLoginClient(liveVoiceHttpClient(), { Instant.fromEpochMilliseconds(currentTime) }, server.url, server.url)

    private fun reply(body: String, status: Int = 200) = SetupServer.Reply(status, body)

    /** The access token expires [number] hours after the start of virtual time. */
    private fun login(number: Int, account: String = "account-1") = CodexLogin(
        idToken = jwt(
            """
            {"email":"person@example.com","n":$number,
             "https://api.openai.com/auth":{"chatgpt_account_id":"$account","chatgpt_user_id":"user-1","chatgpt_plan_type":"plus"}}
            """
        ),
        accessToken = jwt("""{"exp":${3_600 * number}}"""),
        refreshToken = "refresh-$number",
    )

    private fun tokens(number: Int): String = login(number).let {
        """{"id_token":"${it.idToken}","access_token":"${it.accessToken}","refresh_token":"${it.refreshToken}"}"""
    }

    private fun jwt(claims: String) =
        "e30." + Base64.getUrlEncoder().withoutPadding().encodeToString(claims.encodeToByteArray()) + ".signature"

    private class MemoryStore(@Volatile var login: CodexLogin?, private var failures: Int = 0) : CodexLoginStore {
        var loads = 0

        override suspend fun load(): CodexLogin? = login.also { loads++ }

        override suspend fun replace(login: CodexLogin?) {
            check(failures-- <= 0) { "disk full" }
            this.login = login
        }
    }
}
