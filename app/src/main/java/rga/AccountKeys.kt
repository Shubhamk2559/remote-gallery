package rga

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** A random master key, wrapped separately by the password and by a recovery code. */
object AccountKeys {
    private val random = SecureRandom()
    fun bytes(n: Int) = ByteArray(n).also { random.nextBytes(it) }
    private fun derive(password: String, salt: String) = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        .generateSecret(PBEKeySpec(password.toCharArray(), salt.toByteArray(), 600_000, 256)).encoded
    /** Sent to the server in place of the password, so the server cannot derive the wrapping key. */
    fun loginSecret(email: String, password: String): String =
        Base64.getEncoder().encodeToString(derive(password, "rg-auth|" + email.trim().lowercase()))
    fun passwordKey(email: String, password: String) = derive(password, "rg-wrap|" + email.trim().lowercase())
    fun newRecoveryCode() = bytes(20).joinToString("") { "%02X".format(it.toInt() and 255) }.chunked(5).joinToString("-")
    fun recoveryKey(code: String): ByteArray = MessageDigest.getInstance("SHA-256")
        .digest(("rg-recovery|" + code.filter { it.isLetterOrDigit() }.uppercase()).toByteArray())

    /** Proves knowledge of the code for a password reset; cannot be turned into the wrapping key. */
    fun resetProof(code: String): String = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256")
        .digest(("rg-reset|" + code.filter { it.isLetterOrDigit() }.uppercase()).toByteArray()))

    private fun cipher(mode: Int, key: ByteArray, iv: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding")
        .apply { init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv)) }
    fun wrap(key: ByteArray, master: ByteArray): ByteArray {
        val iv = bytes(12)
        return iv + cipher(Cipher.ENCRYPT_MODE, key, iv).doFinal(master)
    }
    /** Throws if the password or recovery code is wrong, or the data was altered. */
    fun unwrap(key: ByteArray, wrapped: ByteArray): ByteArray =
        cipher(Cipher.DECRYPT_MODE, key, wrapped.copyOf(12)).doFinal(wrapped.copyOfRange(12, wrapped.size))
}
