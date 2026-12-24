package ai.koog.prompt.executor.clients.openai

import ai.koog.prompt.executor.clients.openai.CodexAuthenticationException.Reason
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.minutes

/**
 * Supplies the login of [store] to the Codex clients. It renews the login five minutes before the access token
 * expires and after a 401.
 *
 * Each renewal replaces the refresh token, and a second use of the old one can end the login. Share one source per
 * login among all clients and requests, and do not share the stored login with a running Codex CLI. To sign in again,
 * replace the login in the store.
 *
 * A [CodexAuthenticationException] means that the person has to sign in again. After a [CodexTransportException] the
 * login is unchanged and a later request can succeed. Failures of the store are passed on.
 */
public class CodexLoginSource(
    private val store: CodexLoginStore,
    private val client: CodexLoginClient,
) : CodexCredentialSource {
    private val lock = Mutex()

    /** A renewed login that the store has not accepted yet. Losing it would end the login. */
    @Volatile
    private var unsaved: Renewal? = null

    override suspend fun load(): CodexCredentials {
        if (unsaved == null) {
            store.load()?.takeIf { !it.expiresWithin(5) }?.let { return it.credentials }
        }
        return exclusively {
            val login = requireLogin()
            if (!login.expiresWithin(5)) return@exclusively login.credentials
            try {
                renewed(login, "proactive_expiry").credentials
            } catch (failure: CodexTransportException) {
                // The access token still works for the rest of its time.
                if (login.expiresWithin(0)) throw failure else login.credentials
            }
        }
    }

    override suspend fun renew(rejected: CodexCredentials): CodexCredentials = exclusively {
        val login = requireLogin()
        // Another request may have renewed the login while this one was under way.
        if (login.accessToken != rejected.accessToken) login.credentials else renewed(login, "unauthorized_recovery").credentials
    }

    /**
     * Revokes the login at the provider and removes it from the store, even if the provider cannot be reached.
     * Returns whether the provider confirmed the revocation.
     */
    public suspend fun signOut(): Boolean = exclusively {
        val revoked = currentLogin()?.let { client.revoke(it) } ?: false
        store.replace(null)
        revoked
    }

    /** A cancelled caller must not interrupt a renewal, because the provider may already have replaced the token. */
    private suspend fun <T> exclusively(action: suspend () -> T): T =
        lock.withLock { withContext(NonCancellable) { action() } }

    private suspend fun requireLogin(): CodexLogin =
        currentLogin() ?: throw CodexAuthenticationException("No Codex login is stored. Sign in first.", Reason.SIGNED_OUT)

    /** Stores an outstanding renewal first, unless the store received another login meanwhile. */
    private suspend fun currentLogin(): CodexLogin? {
        val stored = store.load()
        val renewal = unsaved ?: return stored
        val current = if (stored?.refreshToken == renewal.replacedToken) {
            renewal.login.also { store.replace(it) }
        } else {
            stored
        }
        unsaved = null
        return current
    }

    private suspend fun renewed(login: CodexLogin, reason: String): CodexLogin {
        val renewed = try {
            client.renew(login, reason)
        } catch (failure: CodexAuthenticationException) {
            // The login in the store may have been renewed or replaced elsewhere meanwhile.
            return store.load()?.takeIf { it.refreshToken != login.refreshToken } ?: throw failure
        }
        unsaved = Renewal(login.refreshToken, renewed)
        return requireLogin()
    }

    private fun CodexLogin.expiresWithin(minutes: Int): Boolean =
        expiresAt?.let { it <= client.clock.now() + minutes.minutes } ?: false

    override fun toString(): String = "CodexLoginSource(<redacted>)"

    private class Renewal(val replacedToken: String, val login: CodexLogin)
}
