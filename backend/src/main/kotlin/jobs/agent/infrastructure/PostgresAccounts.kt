package jobs.agent.infrastructure

import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.PreparedStatement
import java.util.Base64
import java.util.UUID
import javax.sql.DataSource
import jobs.agent.identity.Accounts
import jobs.agent.identity.Profile
import jobs.agent.identity.Session
import jobs.agent.identity.VerifiedIdentity

class PostgresAccounts(private val database: DataSource) : Accounts {
    private val random = SecureRandom()

    override fun open(identity: VerifiedIdentity): Session {
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
        val sql = """
            WITH expired AS (
                DELETE FROM app_session WHERE expires_at <= now()
            ), account AS (
                INSERT INTO app_user (identity_issuer, identity_subject) VALUES (?, ?)
                ON CONFLICT (identity_issuer, identity_subject)
                DO UPDATE SET identity_subject = EXCLUDED.identity_subject RETURNING id
            )
            INSERT INTO app_session (token_digest, user_id, expires_at)
            SELECT ?, id, now() + interval '24 hours' FROM account RETURNING expires_at
        """.trimIndent()
        return database.connection.use { db ->
            db.prepareStatement(sql).use { stmt ->
                stmt.setString(1, identity.issuer)
                stmt.setString(2, identity.subject)
                stmt.setBytes(3, digest(token))
                stmt.executeQuery().use { rows ->
                    check(rows.next())
                    Session(token, rows.getTimestamp("expires_at").toInstant().toString())
                }
            }
        }
    }

    override fun authenticate(token: String): UUID? = database.connection.use { db ->
        db.prepareStatement("SELECT user_id FROM app_session WHERE token_digest = ? AND expires_at > now()").use {
            it.setBytes(1, digest(token))
            it.executeQuery().use { rows -> if (rows.next()) rows.getObject(1, UUID::class.java) else null }
        }
    }

    override fun profile(token: String): Profile? = database.connection.use { db ->
        db.prepareStatement("""
            SELECT u.display_name, u.target_role, u.country_code
            FROM app_user u JOIN app_session s ON u.id = s.user_id
            WHERE s.token_digest = ? AND s.expires_at > now()
        """.trimIndent()).use {
            it.setBytes(1, digest(token))
            it.readProfile()
        }
    }

    override fun replace(token: String, profile: Profile): Profile? = database.connection.use { db ->
        db.prepareStatement("""
            UPDATE app_user u SET display_name = ?, target_role = ?, country_code = ?
            FROM app_session s WHERE u.id = s.user_id AND s.token_digest = ? AND s.expires_at > now()
            RETURNING u.display_name, u.target_role, u.country_code
        """.trimIndent()).use {
            it.setString(1, profile.displayName)
            it.setString(2, profile.targetRole)
            it.setString(3, profile.countryCode)
            it.setBytes(4, digest(token))
            it.readProfile()
        }
    }

    override fun revoke(token: String): Boolean = database.connection.use { db ->
        db.prepareStatement("DELETE FROM app_session WHERE token_digest = ? AND expires_at > now()").use {
            it.setBytes(1, digest(token))
            it.executeUpdate() == 1
        }
    }

    private fun PreparedStatement.readProfile(): Profile? = executeQuery().use {
        if (it.next()) Profile(it.getString("display_name"), it.getString("target_role"), it.getString("country_code"))
        else null
    }

    private fun digest(token: String) = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.US_ASCII))
}
