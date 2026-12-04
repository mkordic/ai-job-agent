package jobs.agent.infrastructure

import java.util.HexFormat
import java.util.UUID
import javax.sql.DataSource
import jobs.agent.ai.ApiKeyVault
import jobs.agent.ai.KeyState
import jobs.agent.ai.KeyStatus
import jobs.agent.ai.RevealedKey
import jobs.agent.ai.SecretsUnavailable
import jobs.agent.security.SecretBox
import jobs.agent.security.SecretUnreadable
import jobs.agent.security.Sealed
import org.slf4j.LoggerFactory

/** Stores BYOK keys encrypted. Without a [box] keys can be neither stored nor read. */
class PostgresApiKeyVault(private val database: DataSource, private val box: SecretBox?) : ApiKeyVault {
    private val log = LoggerFactory.getLogger(PostgresApiKeyVault::class.java)

    override fun store(userId: UUID, provider: String, apiKey: String) {
        val box = box ?: throw SecretsUnavailable()
        val plaintext = apiKey.toByteArray(Charsets.UTF_8)
        val sealed = try {
            box.seal(plaintext, associatedData(userId, provider))
        } finally {
            plaintext.fill(0)
        }
        database.connection.use { db ->
            db.prepareStatement("""
                INSERT INTO api_credential (user_id, provider, ciphertext, nonce, master_key_id, hint) VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (user_id, provider) DO UPDATE SET ciphertext = EXCLUDED.ciphertext, nonce = EXCLUDED.nonce,
                    master_key_id = EXCLUDED.master_key_id, hint = EXCLUDED.hint, status = 'active', updated_at = now()
            """.trimIndent()).use {
                it.setObject(1, userId)
                it.setString(2, provider)
                it.setBytes(3, sealed.ciphertext)
                it.setBytes(4, sealed.nonce)
                it.setString(5, sealed.keyId)
                it.setString(6, apiKey.takeLast(4))
                it.executeUpdate()
            }
        }
    }

    override fun state(userId: UUID, provider: String): KeyState = database.connection.use { db ->
        db.prepareStatement("SELECT status, hint, master_key_id FROM api_credential WHERE user_id = ? AND provider = ?").use {
            it.setObject(1, userId)
            it.setString(2, provider)
            it.executeQuery().use { rows ->
                when {
                    !rows.next() -> KeyState(KeyStatus.Missing, null)
                    rows.getString(1) == "rejected" -> KeyState(KeyStatus.Rejected, rows.getString(2))
                    box == null || rows.getString(3) != box.keyId -> KeyState(KeyStatus.Unreadable, rows.getString(2))
                    else -> KeyState(KeyStatus.Active, rows.getString(2))
                }
            }
        }
    }

    override fun reveal(userId: UUID, provider: String): RevealedKey? {
        val box = box ?: return null
        val sealed = database.connection.use { db ->
            db.prepareStatement("""
                SELECT ciphertext, nonce, master_key_id FROM api_credential WHERE user_id = ? AND provider = ? AND status = 'active'
            """.trimIndent()).use {
                it.setObject(1, userId)
                it.setString(2, provider)
                it.executeQuery().use { rows -> if (rows.next()) Sealed(rows.getBytes(2), rows.getBytes(1), rows.getString(3)) else null }
            }
        } ?: return null
        return try {
            val plaintext = box.open(sealed, associatedData(userId, provider))
            RevealedKey(String(plaintext, Charsets.UTF_8), HexFormat.of().formatHex(sealed.nonce)).also { plaintext.fill(0) }
        } catch (_: SecretUnreadable) {
            log.atWarn().addKeyValue("provider", provider).log("Stored API key cannot be decrypted")
            null
        }
    }

    override fun isCurrent(userId: UUID, provider: String, version: String): Boolean = database.connection.use { db ->
        db.prepareStatement("SELECT 1 FROM api_credential WHERE user_id = ? AND provider = ? AND nonce = ? AND status = 'active'").use {
            it.setObject(1, userId)
            it.setString(2, provider)
            it.setBytes(3, HexFormat.of().parseHex(version))
            it.executeQuery().use { rows -> rows.next() }
        }
    }

    override fun markRejected(userId: UUID, provider: String, version: String) {
        database.connection.use { db ->
            // Matching the nonce leaves a key stored during the failed call untouched.
            db.prepareStatement("UPDATE api_credential SET status = 'rejected', updated_at = now() WHERE user_id = ? AND provider = ? AND nonce = ?").use {
                it.setObject(1, userId)
                it.setString(2, provider)
                it.setBytes(3, HexFormat.of().parseHex(version))
                it.executeUpdate()
            }
        }
    }

    override fun delete(userId: UUID, provider: String) {
        database.connection.use { db ->
            db.prepareStatement("DELETE FROM api_credential WHERE user_id = ? AND provider = ?").use {
                it.setObject(1, userId)
                it.setString(2, provider)
                it.executeUpdate()
            }
        }
    }

    private fun associatedData(userId: UUID, provider: String) = "ai-job-agent/api-key/v1|$userId|$provider".toByteArray(Charsets.UTF_8)
}
