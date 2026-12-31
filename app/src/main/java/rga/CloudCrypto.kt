package rga
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.*
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-end encryption for cloud media. The server only ever sees the output.
 *
 * File: "RG01" | key epoch (4) | plain length (8) | salt (16) | chunks of 256 KiB, each AES-256-GCM.
 * Every chunk authenticates the header, its index and the object name, so chunks cannot be
 * reordered, truncated or moved to another object. Chunks decrypt independently (video seeking).
 */
object CloudCrypto {
 const val CHUNK = 256 * 1024
 const val HEADER = 32
 private const val TAG = 16

 fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)
 fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
 private fun hmac(key: ByteArray, data: ByteArray) = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }

 fun sha256(f: File): ByteArray {
  val d = MessageDigest.getInstance("SHA-256")
  f.inputStream().use { s -> val buf = ByteArray(65536); while (true) { val n = s.read(buf); if (n < 0) break; d.update(buf, 0, n) } }
  return d.digest()
 }

 /** Server-side id of a photo or video. Keyed, so the server cannot test for known files. */
 fun mediaKey(galleryKey: ByteArray, plain: File) = hex(hmac(galleryKey, "id".toByteArray() + sha256(plain))).take(32)

 private fun gcm(mode: Int, key: ByteArray, iv: ByteArray, aad: ByteArray, data: ByteArray) =
  Cipher.getInstance("AES/GCM/NoPadding").run { init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv)); updateAAD(aad); doFinal(data) }
 private fun iv(chunk: Long) = ByteBuffer.allocate(12).putInt(0).putLong(chunk).array()
 private fun chunks(length: Long) = maxOf(1L, (length + CHUNK - 1) / CHUNK)
 private fun aad(header: ByteArray, chunk: Long, name: String) = header + iv(chunk) + name.toByteArray()

 /** Deterministic for the same key, name and content, so an interrupted upload can resume. */
 fun encrypt(galleryKey: ByteArray, epoch: Int, name: String, plain: File, out: OutputStream) {
  val length = plain.length()
  val salt = hmac(galleryKey, "salt|$name|".toByteArray() + sha256(plain)).copyOf(16)
  val header = ByteBuffer.allocate(HEADER).put("RG01".toByteArray()).putInt(epoch).putLong(length).put(salt).array()
  val key = hmac(galleryKey, "file".toByteArray() + salt)
  RandomAccessFile(plain, "r").use { f ->
   out.write(header)
   for (i in 0 until chunks(length)) {
    val part = ByteArray(minOf(CHUNK.toLong(), length - i * CHUNK).toInt()).also { f.readFully(it) }
    out.write(gcm(Cipher.ENCRYPT_MODE, key, iv(i), aad(header, i, name), part))
   }
  }
 }

 /** Random access reader over one encrypted object, given its first [HEADER] bytes. */
 class Reader(galleryKey: ByteArray, private val name: String, private val header: ByteArray) {
  val epoch: Int
  val length: Long
  private val key: ByteArray
  init {
   require(header.size == HEADER && String(header, 0, 4) == "RG01") { "not an encrypted media file" }
   val b = ByteBuffer.wrap(header, 4, HEADER - 4); epoch = b.int; length = b.long
   require(length >= 0)
   key = hmac(galleryKey, "file".toByteArray() + ByteArray(16).also { b.get(it) })
  }
  val count get() = chunks(length)
  /** Inclusive byte range of a chunk inside the encrypted object, for an HTTP Range header. */
  fun range(chunk: Long): LongRange {
   require(chunk in 0 until count)
   val start = HEADER + chunk * (CHUNK + TAG)
   return start until start + minOf(CHUNK.toLong(), length - chunk * CHUNK) + TAG
  }
  fun open(chunk: Long, sealed: ByteArray): ByteArray = gcm(Cipher.DECRYPT_MODE, key, iv(chunk), aad(header, chunk, name), sealed)
 }

 /** Small strings such as file names, in the same format as media. */
 fun sealText(galleryKey: ByteArray, epoch: Int, name: String, text: String, dir: File): String {
  dir.mkdirs(); val f = File.createTempFile("text", null, dir)
  try { f.writeText(text); val out = java.io.ByteArrayOutputStream(); encrypt(galleryKey, epoch, name, f, out); return Base64.getEncoder().encodeToString(out.toByteArray()) }
  finally { f.delete() }
 }
 fun openText(galleryKey: ByteArray, name: String, sealed: String): String {
  val all = Base64.getDecoder().decode(sealed)
  val r = Reader(galleryKey, name, all.copyOf(HEADER))
  return (0 until r.count).joinToString("") { i -> r.range(i).let { String(r.open(i, all.copyOfRange(it.first.toInt(), it.last.toInt() + 1))) } }
 }

 // Device keys. On Android the identity key should be generated in the Keystore.
 fun newKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").run { initialize(ECGenParameterSpec("secp256r1")); generateKeyPair() }
 fun encode(k: PublicKey): String = Base64.getEncoder().encodeToString(k.encoded)
 fun publicKey(s: String): PublicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(s)))
 fun sign(k: PrivateKey, data: ByteArray): String =
  Base64.getEncoder().encodeToString(Signature.getInstance("SHA256withECDSA").run { initSign(k); update(data); sign() })

 /** Shown on both phones at approval time; a server that swaps keys changes this number. */
 fun fingerprint(identity: String, box: String): String =
  sha256("$identity|$box".toByteArray()).take(12).chunked(2).joinToString(" ") { "%05d".format((it[0].toInt() and 255) * 256 + (it[1].toInt() and 255)) }

 private fun wrapKey(shared: ByteArray, ephemeral: String, recipient: String) =
  hmac(hmac("rg-wrap-v1".toByteArray(), shared), "$ephemeral|$recipient".toByteArray() + byteArrayOf(1))
 private fun agree(own: PrivateKey, other: PublicKey) = KeyAgreement.getInstance("ECDH").run { init(own); doPhase(other, true); generateSecret() }

 /** Gives one approved viewer the gallery key. Signed, so the server cannot substitute its own. */
 fun wrap(galleryKey: ByteArray, owner: String, viewer: String, viewerBox: String, ownerIdentity: PrivateKey): String {
  val eph = newKeyPair(); val e = encode(eph.public)
  val key = wrapKey(agree(eph.private, publicKey(viewerBox)), e, viewerBox)
  val sealed = gcm(Cipher.ENCRYPT_MODE, key, ByteArray(12), "$owner|$viewer".toByteArray(), galleryKey)
  val body = "$e.${Base64.getEncoder().encodeToString(sealed)}"
  return "$body.${sign(ownerIdentity, "$owner|$viewer|$body".toByteArray())}"
 }
 fun unwrap(wrapped: String, owner: String, viewer: String, viewerBox: KeyPair, ownerIdentity: PublicKey): ByteArray {
  val (e, sealed, sig) = wrapped.split(".").also { require(it.size == 3) }
  val valid = Signature.getInstance("SHA256withECDSA").run { initVerify(ownerIdentity); update("$owner|$viewer|$e.$sealed".toByteArray()); verify(Base64.getDecoder().decode(sig)) }
  if (!valid) throw GeneralSecurityException("gallery key is not signed by its owner")
  val key = wrapKey(agree(viewerBox.private, publicKey(e)), e, encode(viewerBox.public))
  return gcm(Cipher.DECRYPT_MODE, key, ByteArray(12), "$owner|$viewer".toByteArray(), Base64.getDecoder().decode(sealed))
 }
}
