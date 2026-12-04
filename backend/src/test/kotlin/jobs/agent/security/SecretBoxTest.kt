package jobs.agent.security

import java.util.Base64
import kotlin.test.*

class SecretBoxTest {
    private val box = SecretBox(ByteArray(32) { it.toByte() })
    private val owner = "ai-job-agent/api-key/v1|user-a|anthropic".toByteArray()

    @Test
    fun sealsWithFreshNoncesAndOpensOnlyWithTheSameAssociatedData() {
        val secret = "sk-ant-test-0123456789abcdef".toByteArray()
        val first = box.seal(secret, owner)
        val second = box.seal(secret, owner)
        assertFalse(first.nonce.contentEquals(second.nonce), "Each seal uses a new nonce")
        assertFalse(String(first.ciphertext, Charsets.ISO_8859_1).contains("sk-ant"), "No plaintext in the ciphertext")
        assertContentEquals(secret, box.open(first, owner))
        assertFailsWith<SecretUnreadable>("Another owner cannot open it") {
            box.open(first, "ai-job-agent/api-key/v1|user-b|anthropic".toByteArray())
        }
        val tampered = Sealed(first.nonce, first.ciphertext.copyOf().also { it[0] = (it[0] + 1).toByte() }, first.keyId)
        assertFailsWith<SecretUnreadable> { box.open(tampered, owner) }
    }

    @Test
    fun anotherMasterKeyCannotOpenAndIsDetectedByItsId() {
        val sealed = box.seal("secret".toByteArray(), owner)
        val other = SecretBox(ByteArray(32) { 9 })
        assertNotEquals(box.keyId, other.keyId)
        assertFailsWith<SecretUnreadable> { other.open(sealed, owner) }
    }

    @Test
    fun readsTheMasterKeyFromBase64AndRejectsMalformedValues() {
        assertNull(SecretBox.fromEnvironment(null))
        assertNull(SecretBox.fromEnvironment(" "))
        val encoded = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
        assertEquals(box.keyId, SecretBox.fromEnvironment(encoded)!!.keyId)
        assertFailsWith<IllegalArgumentException> { SecretBox.fromEnvironment(Base64.getEncoder().encodeToString(ByteArray(16))) }
        assertFailsWith<IllegalArgumentException> { SecretBox.fromEnvironment("not base64!") }
    }
}
