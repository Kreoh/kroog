package ai.koog.prompt.executor.clients.openai

import ai.koog.utils.time.KoogClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * Keeps one login in a file with the format of the Codex CLI's auth.json. Fields that Kroog does not know are kept.
 *
 * Each change replaces the file as a whole, readable by its owner only on file systems with POSIX permissions. The
 * folder must exist and be writable, so mount the folder instead of the single file into a container. Use a file of
 * its own for each login, because a running Codex CLI would renew the same login.
 */
public class CodexAuthFileStore(
    private val path: Path,
    private val clock: KoogClock = KoogClock.System,
) : CodexLoginStore {
    override suspend fun load(): CodexLogin? = withContext(Dispatchers.IO) { login(read()) }

    override suspend fun replace(login: CodexLogin?): Unit = withContext(Dispatchers.IO) {
        if (login == null && !Files.exists(path)) return@withContext
        val previous = try {
            read()
        } catch (_: CodexAuthenticationException) {
            emptyMap() // Signing in again repairs a malformed file.
        }
        val others = previous - setOf("auth_mode", "tokens", "last_refresh")
        write(if (login == null) others else others + login.fields(previous))
    }

    private fun CodexLogin.fields(previous: Map<String, JsonElement>): Map<String, JsonElement> {
        val old = try {
            login(previous)
        } catch (_: CodexAuthenticationException) {
            null
        }
        // Codex also stores which login the tokens belong to. That must not pass on to another person.
        val samePerson = old != null && old.accountId == accountId && old.userId == userId
        val others = if (samePerson) previous["tokens"] as JsonObject else emptyMap()
        val tokens = mapOf(
            "id_token" to idToken,
            "access_token" to accessToken,
            "refresh_token" to refreshToken,
            "account_id" to accountId,
        )
        return mapOf(
            "auth_mode" to JsonPrimitive("chatgpt"),
            "tokens" to JsonObject(others + tokens.mapValues { JsonPrimitive(it.value) }),
            "last_refresh" to JsonPrimitive(clock.now().toString()),
        )
    }

    private fun login(root: Map<String, JsonElement>): CodexLogin? {
        val tokens = root["tokens"] as? JsonObject ?: return null
        return try {
            CodexLogin(
                idToken = tokens.text("id_token").orEmpty(),
                accessToken = tokens.text("access_token").orEmpty(),
                refreshToken = tokens.text("refresh_token").orEmpty(),
                accountId = tokens.text("account_id"),
            )
        } catch (_: IllegalArgumentException) {
            throw CodexAuthenticationException("The Codex login file contains no complete login. Sign in again.")
        }
    }

    private fun read(): Map<String, JsonElement> {
        if (!Files.exists(path)) return emptyMap()
        val text = if (Files.size(path) > MAX_BYTES) null else Files.readAllBytes(path).decodeToString()
        return text?.jsonObjectOrNull()
            ?: throw CodexAuthenticationException("The Codex login file is too large or malformed. Sign in again.")
    }

    private fun write(root: Map<String, JsonElement>) {
        // Replacing a symbolic link itself would leave its target outdated.
        val target = if (Files.exists(path)) path.toRealPath() else path.toAbsolutePath()
        // The JDK creates temporary files for the owner only where the file system supports it.
        val temporary = Files.createTempFile(target.parent, ".auth-", null)
        try {
            FileChannel.open(temporary, StandardOpenOption.WRITE).use { file ->
                val bytes = ByteBuffer.wrap(JsonObject(root).toString().encodeToByteArray())
                while (bytes.hasRemaining()) file.write(bytes)
                file.force(true)
            }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    override fun toString(): String = "CodexAuthFileStore(<explicit path>)"

    private companion object {
        const val MAX_BYTES = 1_048_576L
    }
}
