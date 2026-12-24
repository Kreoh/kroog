package ai.koog.prompt.executor.clients.openai

import ai.koog.http.client.KoogHttpClientException
import ai.koog.prompt.executor.clients.openai.CodexAuthenticationException.Reason
import ai.koog.utils.time.KoogClock
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Signs people in to ChatGPT with a code and reads the usage of their plan, without the Codex CLI. One client can
 * serve all people. [CodexLoginSource] keeps a login renewed and signs it out.
 *
 * A [CodexAuthenticationException] needs a person, and its reason says why. A [CodexTransportException] is a failure
 * that may pass. Neither contains tokens, codes or the provider's text.
 *
 * Requests go to `auth.openai.com` and `chatgpt.com` only. The HTTP client is caller-owned and must not follow
 * redirects (the JDK default), because a redirect could carry a token to another host. The provider does not document
 * these requests, so they can change without notice.
 */
public class CodexLoginClient internal constructor(
    private val httpClient: HttpClient,
    internal val clock: KoogClock,
    private val authBaseUrl: String,
    private val backendBaseUrl: String,
) {
    public constructor(
        httpClient: HttpClient = liveVoiceHttpClient(),
        clock: KoogClock = KoogClock.System,
    ) : this(httpClient, clock, "https://auth.openai.com", "https://chatgpt.com/backend-api")

    init {
        require(httpClient.followRedirects() == HttpClient.Redirect.NEVER) { "The HTTP client must not follow redirects" }
    }

    /** Requests a code for one person. Show it together with its page, then call [awaitLogin]. */
    public suspend fun requestDeviceCode(): CodexDeviceCode {
        val expiresAt = clock.now() + 15.minutes
        val answer = try {
            authJson("/api/accounts/deviceauth/usercode", "client_id" to CLIENT_ID)
        } catch (failure: KoogHttpClientException) {
            if (failure.statusCode != 404) throw failure.asCodexTransportFailure("sign-in")
            throw CodexAuthenticationException("OpenAI does not offer sign-in with a code", Reason.DEVICE_CODE_UNAVAILABLE)
        }.jsonObjectOrNull()
        return CodexDeviceCode(
            verificationUrl = "$authBaseUrl/codex/device",
            userCode = answer?.text("user_code") ?: answer?.text("usercode") ?: throw invalidAnswer(),
            expiresAt = expiresAt,
            deviceId = answer?.text("device_auth_id") ?: throw invalidAnswer(),
            interval = (answer.text("interval")?.toLongOrNull()?.takeIf { it > 0 } ?: 5).seconds,
        )
    }

    /**
     * Waits until the person has entered [code] and returns the new login, which the caller stores. Cancel the
     * coroutine to stop waiting. After a [CodexTransportException], waiting for the same code can be tried again.
     */
    public suspend fun awaitLogin(code: CodexDeviceCode): CodexLogin {
        while (true) {
            val answer = askForAuthorisation(code)
            if (answer != null) return exchange(answer)
            val remaining = code.expiresAt - clock.now()
            if (!remaining.isPositive()) {
                throw CodexAuthenticationException("The sign-in code has expired", Reason.DEVICE_CODE_EXPIRED)
            }
            delay(minOf(code.interval, remaining))
        }
    }

    /** Returns null while the person has not finished. The provider reports that with 403 or 404. */
    private suspend fun askForAuthorisation(code: CodexDeviceCode): String? = try {
        authJson("/api/accounts/deviceauth/token", "device_auth_id" to code.deviceId, "user_code" to code.userCode)
    } catch (failure: KoogHttpClientException) {
        if (failure.statusCode == 403 || failure.statusCode == 404) null else throw failure.asSignInFailure()
    }

    private suspend fun exchange(authorisation: String): CodexLogin {
        val granted = authorisation.jsonObjectOrNull()
        val form = mapOf(
            "grant_type" to "authorization_code",
            "client_id" to CLIENT_ID,
            "code" to (granted?.text("authorization_code") ?: throw invalidAnswer()),
            "redirect_uri" to "$authBaseUrl/deviceauth/callback",
            "code_verifier" to (granted.text("code_verifier") ?: throw invalidAnswer()),
        ).entries.joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, Charsets.UTF_8)}" }
        val answer = try {
            auth("/oauth/token", "application/x-www-form-urlencoded", form)
        } catch (failure: KoogHttpClientException) {
            throw failure.asSignInFailure()
        }
        return login(answer)
    }

    /** The caller must prevent a second renewal of the same login and store the result before using it. */
    internal suspend fun renew(login: CodexLogin, reason: String): CodexLogin {
        val answer = try {
            authJson(
                "/oauth/token",
                "client_id" to CLIENT_ID,
                "grant_type" to "refresh_token",
                "refresh_token" to login.refreshToken,
                "refresh_reason" to reason,
                timeoutSeconds = 45,
            )
        } catch (failure: KoogHttpClientException) {
            throw failure.asRenewalFailure()
        }
        return login(answer, login)
    }

    /** Returns whether the provider confirmed the revocation. */
    internal suspend fun revoke(login: CodexLogin): Boolean = try {
        authJson(
            "/oauth/revoke",
            "token" to login.refreshToken,
            "token_type_hint" to "refresh_token",
            "client_id" to CLIENT_ID,
            timeoutSeconds = 10,
        )
        true
    } catch (_: KoogHttpClientException) {
        false
    }

    /** Reads how much of the plan is used. */
    public suspend fun usage(credentials: CodexCredentialSource): CodexUsage {
        val answer = credentials.authorised("usage request") {
            val request = HttpRequest.newBuilder(URI.create("$backendBaseUrl/wham/usage"))
            it.identityHeaders().forEach { (name, value) -> request.header(name, value) }
            httpClient.exchange(request.build()).body()
        }.jsonObjectOrNull() ?: throw invalidAnswer()
        return CodexUsage(
            plan = answer.text("plan_type"),
            limitReached = answer.text("rate_limit", "limit_reached") == "true" ||
                answer.text("rate_limit", "allowed") == "false" ||
                answer.text("rate_limit_reached_type", "type") != null,
            windows = listOf("primary_window", "secondary_window").mapNotNull { name ->
                ((answer["rate_limit"] as? JsonObject)?.get(name) as? JsonObject)?.usageWindow()
            },
        )
    }

    private fun JsonObject.usageWindow() = CodexUsageWindow(
        usedPercent = text("used_percent")?.toDoubleOrNull() ?: throw invalidAnswer(),
        length = text("limit_window_seconds")?.toLongOrNull()?.seconds ?: throw invalidAnswer(),
        resetsAt = text("reset_at")?.toLongOrNull()?.let(Instant::fromEpochSeconds) ?: throw invalidAnswer(),
    )

    /** A renewal may leave out tokens that stay the same. */
    private fun login(answer: String, previous: CodexLogin? = null): CodexLogin {
        val tokens = answer.jsonObjectOrNull() ?: throw invalidAnswer()
        return try {
            CodexLogin(
                idToken = tokens.text("id_token") ?: previous?.idToken ?: throw invalidAnswer(),
                accessToken = tokens.text("access_token") ?: previous?.accessToken ?: throw invalidAnswer(),
                refreshToken = tokens.text("refresh_token") ?: previous?.refreshToken ?: throw invalidAnswer(),
                accountId = previous?.accountId,
            )
        } catch (_: IllegalArgumentException) {
            throw invalidAnswer()
        }
    }

    private suspend fun authJson(path: String, vararg fields: Pair<String, String>, timeoutSeconds: Long = 30): String {
        val body = JsonObject(fields.associate { (name, value) -> name to JsonPrimitive(value) })
        return auth(path, "application/json", body.toString(), timeoutSeconds)
    }

    private suspend fun auth(path: String, contentType: String, body: String, timeoutSeconds: Long = 30): String {
        val request = HttpRequest.newBuilder(URI.create("$authBaseUrl$path"))
            .header("Content-Type", contentType)
            .POST(HttpRequest.BodyPublishers.ofString(body))
        codexClientHeaders.forEach { (name, value) -> request.header(name, value) }
        return httpClient.exchange(request.build(), timeoutSeconds).body()
    }

    private fun KoogHttpClientException.asSignInFailure(): Exception = when (statusCode) {
        null, 408, 429, in 300..399, in 500..599 -> asCodexTransportFailure("sign-in")
        else -> CodexAuthenticationException("OpenAI refused the sign-in (HTTP $statusCode)", Reason.SIGN_IN_REFUSED)
    }

    private fun KoogHttpClientException.asRenewalFailure(): Exception {
        val answer = errorBody?.jsonObjectOrNull()
        val code = (answer?.text("error") ?: answer?.text("error", "code") ?: answer?.text("code"))?.lowercase()
        val (reason, text) = when (code) {
            "refresh_token_expired" -> Reason.LOGIN_EXPIRED to "has expired"
            "refresh_token_reused" -> Reason.LOGIN_ALREADY_USED to "was already renewed elsewhere"
            "refresh_token_invalidated" -> Reason.LOGIN_REVOKED to "was revoked"
            else -> {
                if (statusCode != 401 && !(statusCode == 400 && code == "invalid_grant")) {
                    return asCodexTransportFailure("login renewal")
                }
                Reason.OTHER to "was rejected"
            }
        }
        return CodexAuthenticationException("The Codex login $text. Sign in again.", reason)
    }

    private fun invalidAnswer() = CodexTransportException("OpenAI returned an invalid answer")

    private companion object {
        /** OpenAI's public identifier for Codex, which every Codex login is issued to. */
        const val CLIENT_ID = "app_EMoamEEZ73f0CkXaXp7hrann"
    }
}

/**
 * A code that signs one person in. Show it only to the person who asked for it, because entering it gives this
 * application access to the account. String representations leave the code out.
 *
 * @property verificationUrl Page on which the person signs in and enters the code.
 * @property userCode Code to enter.
 * @property expiresAt When the code stops working.
 */
public class CodexDeviceCode internal constructor(
    public val verificationUrl: String,
    public val userCode: String,
    public val expiresAt: Instant,
    internal val deviceId: String,
    internal val interval: Duration,
) {
    override fun toString(): String = "CodexDeviceCode(<redacted>)"
}

/**
 * How much of a plan is used.
 *
 * @property plan The provider's name for the plan.
 * @property limitReached Whether the provider reports that a limit of the plan or workspace is reached.
 * @property windows The periods that the plan limits, in the order of the provider. A plan can have none.
 */
public data class CodexUsage(
    public val plan: String?,
    public val limitReached: Boolean,
    public val windows: List<CodexUsageWindow>,
)

/**
 * One limited period of a plan.
 *
 * @property usedPercent Used share of the allowance, from 0 to 100.
 * @property length Length of the period.
 * @property resetsAt When the allowance is full again.
 */
public data class CodexUsageWindow(
    public val usedPercent: Double,
    public val length: Duration,
    public val resetsAt: Instant,
)
