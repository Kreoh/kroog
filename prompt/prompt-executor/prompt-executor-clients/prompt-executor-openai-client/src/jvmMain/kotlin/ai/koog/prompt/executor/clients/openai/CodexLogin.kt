package ai.koog.prompt.executor.clients.openai

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.util.Base64
import kotlin.time.Instant

/**
 * The tokens of one ChatGPT login. Keep them as safe as a password: the refresh token gives lasting access to the
 * account. String representations never include a token or the email address.
 *
 * To store a login, keep the three tokens and [accountId], and pass them to this constructor again.
 *
 * @param accountId Account to use, or null to read it from the tokens.
 */
public class CodexLogin(
    public val idToken: String,
    public val accessToken: String,
    public val refreshToken: String,
    accountId: String? = null,
) {
    private val identity = codexClaims(idToken)
    private val access = codexClaims(accessToken)

    internal val credentials: CodexCredentials = CodexCredentials(
        accessToken,
        requireNotNull(accountId ?: claim(AUTH_CLAIMS, "chatgpt_account_id")) { "The Codex login names no account" },
    )
    internal val userId: String? = claim(AUTH_CLAIMS, "chatgpt_user_id")

    /** The ChatGPT account or workspace that requests are charged to. */
    public val accountId: String = credentials.accountId

    /** The person's email address, if the tokens name it. */
    public val email: String? = claim("email") ?: claim("https://api.openai.com/profile", "email")

    /** The provider's name for the plan at the last renewal, such as `plus`, `pro` or `business`. */
    public val plan: String? = claim(AUTH_CLAIMS, "chatgpt_plan_type")

    /** When the access token expires, if it says so. [CodexLoginSource] renews it earlier. */
    public val expiresAt: Instant? = access?.text("exp")?.toLongOrNull()?.let(Instant::fromEpochSeconds)

    init {
        require(idToken.isNotBlank() && refreshToken.isNotBlank()) { "A Codex login requires an ID and a refresh token" }
    }

    private fun claim(vararg path: String): String? =
        listOf(identity, access).firstNotNullOfOrNull { it?.text(*path)?.takeIf(String::isNotBlank) }

    override fun toString(): String = "CodexLogin(<redacted>)"

    private companion object {
        const val AUTH_CLAIMS = "https://api.openai.com/auth"
    }
}

/**
 * Keeps one login. An application with several people creates one store per person, for example for a database row.
 * [CodexLoginSource] passes failures of the store on unchanged.
 */
public interface CodexLoginStore {
    /** Returns the stored login, or null if there is none. */
    public suspend fun load(): CodexLogin?

    /** Replaces the stored login, and removes it if [login] is null. The change must be durable on return. */
    public suspend fun replace(login: CodexLogin?)
}

/** Reads the claims without checking the signature, because they only describe a token that the provider checks. */
internal fun codexClaims(token: String): JsonObject? {
    val parts = token.split('.')
    if (parts.size != 3) return null
    return try {
        Base64.getUrlDecoder().decode(parts[1]).decodeToString().jsonObjectOrNull()
    } catch (_: IllegalArgumentException) {
        null
    }
}

/** Drops the parser's error, which quotes the text. */
internal fun String.jsonObjectOrNull(): JsonObject? = try {
    Json.parseToJsonElement(this) as? JsonObject
} catch (_: SerializationException) {
    null
}
