package rga
import java.util.Base64
import okhttp3.*
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.*

val http: OkHttpClient = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build()
fun random(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }
fun b64(b: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(b)

/** code = wss://relay|room|key. The key stays on the two phones (end-to-end AES-GCM). */
class Link(val code: String, private val role: String) {
 private val p = code.trim().split("|").also { require(it.size == 3 && it[0].startsWith("wss://")) }
 private val key = SecretKeySpec(Base64.getUrlDecoder().decode(p[2]), "AES")
 fun open(l: WebSocketListener) = http.newWebSocket(Request.Builder().url("${p[0]}/?room=${p[1]}&role=$role").build(), l)
 private fun cipher(mode: Int, iv: ByteArray, from: String) = Cipher.getInstance("AES/GCM/NoPadding").apply {
  init(mode, key, GCMParameterSpec(128, iv)); updateAAD(from.toByteArray()) }
 fun send(ws: WebSocket, head: JSONObject, body: ByteArray = ByteArray(0)) { ws.send(seal(head, body).toByteString()) }
 fun seal(head: JSONObject, body: ByteArray = ByteArray(0)): ByteArray {
  val h = head.toString().toByteArray(); val iv = random(12)
  val plain = ByteBuffer.allocate(4 + h.size + body.size).putInt(h.size).put(h).put(body).array()
  return iv + cipher(Cipher.ENCRYPT_MODE, iv, role).doFinal(plain)
 }
 fun read(m: ByteString): Pair<JSONObject, ByteArray> {
  val a = m.toByteArray()
  val b = ByteBuffer.wrap(cipher(Cipher.DECRYPT_MODE, a.copyOf(12), if (role == "host") "guest" else "host").doFinal(a, 12, a.size - 12))
  val h = ByteArray(b.int).also { b.get(it) }
  return JSONObject(String(h)) to ByteArray(b.remaining()).also { b.get(it) }
 }
}
