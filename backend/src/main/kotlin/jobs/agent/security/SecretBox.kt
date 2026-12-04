package jobs.agent.security

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.HexFormat
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class Sealed(val nonce: ByteArray, val ciphertext: ByteArray, val keyId: String)

/** The ciphertext was altered, bound to other associated data or sealed under another master key. */
class SecretUnreadable : Exception("Secret cannot be decrypted")

/**
 * AES-256-GCM envelope for user secrets (ADR-008). The master key lives outside the database and the repository.
 * Associated data binds each ciphertext to its owner so that a copied row cannot be opened for another user.
 */
class SecretBox(masterKey: ByteArray, private val random: SecureRandom = SecureRandom()) {
    private val key = SecretKeySpec(masterKey.copyOf(), "AES")

    /** Identifies the master key without revealing it, so that rotation can be detected. */
    val keyId: String

    init {
        require(masterKey.size == 32) { "The master key must be 32 bytes" }
        val digest = MessageDigest.getInstance("SHA-256").apply {
            update("ai-job-agent/master-key-id".toByteArray(Charsets.UTF_8))
            update(masterKey)
        }.digest()
        keyId = HexFormat.of().formatHex(digest, 0, 8)
    }

    fun seal(plaintext: ByteArray, associatedData: ByteArray): Sealed {
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce))
            updateAAD(associatedData)
        }
        return Sealed(nonce, cipher.doFinal(plaintext), keyId)
    }

    fun open(sealed: Sealed, associatedData: ByteArray): ByteArray {
        if (sealed.keyId != keyId || sealed.nonce.size != NONCE_BYTES) throw SecretUnreadable()
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, sealed.nonce))
            updateAAD(associatedData)
        }
        return try {
            cipher.doFinal(sealed.ciphertext)
        } catch (_: AEADBadTagException) {
            throw SecretUnreadable()
        }
    }

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val NONCE_BYTES = 12
        private const val TAG_BITS = 128

        /** Reads SECRETS_MASTER_KEY, 32 random bytes in base64. Returns null when it is unset. */
        fun fromEnvironment(value: String? = System.getenv("SECRETS_MASTER_KEY")): SecretBox? {
            if (value.isNullOrBlank()) return null
            val bytes = try {
                Base64.getDecoder().decode(value.trim())
            } catch (_: IllegalArgumentException) {
                null
            }
            require(bytes != null && bytes.size == 32) { "SECRETS_MASTER_KEY must be 32 bytes encoded in base64" }
            return SecretBox(bytes).also { bytes.fill(0) }
        }
    }
}
