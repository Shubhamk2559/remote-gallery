package rga
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.PrivateKey

class Reply(val status: Int, val body: ByteArray) { val text get() = String(body) }
fun interface Transport { fun send(method: String, url: String, headers: Map<String, String>, body: ByteArray?): Reply }
class ApiException(val status: Int, message: String) : IOException(message)

/**
 * Signed client for cloud/server.js. Blocking: call from Dispatchers.IO or a Worker.
 * [server] is an origin such as https://example.com, without a path.
 */
class CloudApi(private val server: String, private val identity: PrivateKey, private val transport: Transport,
               var device: String = "", private val pause: (Long) -> Unit = { Thread.sleep(it) }) {

 fun call(method: String, path: String, body: ByteArray = ByteArray(0), extra: Map<String, String> = emptyMap()): Reply {
  var attempt = 0
  while (true) {
   // Signed again on every attempt: the server rejects a reused nonce.
   val time = System.currentTimeMillis().toString()
   val nonce = CloudCrypto.hex(random(16))
   val text = listOf(method, path, time, nonce, CloudCrypto.hex(CloudCrypto.sha256(body))).joinToString("\n")
   val headers = extra + mapOf("x-device" to device, "x-time" to time, "x-nonce" to nonce, "x-sig" to CloudCrypto.sign(identity, text.toByteArray()))
   val reply = try { transport.send(method, server + path, headers, if (method == "GET") null else body) }
    catch (e: IOException) { if (++attempt >= 4) throw e; null }
   if (reply != null) {
    if (reply.status in 200..299) return reply
    if (reply.status !in listOf(429, 502, 503, 504) || ++attempt >= 4) {
     throw ApiException(reply.status, Regex("\"error\":\"([^\"]*)\"").find(reply.text)?.groupValues?.get(1) ?: "HTTP ${reply.status}")
    }
   }
   pause(500L shl attempt)
  }
 }

 fun post(path: String, json: String = "", extra: Map<String, String> = emptyMap()) = call("POST", path, json.toByteArray(), extra).text
 fun get(path: String) = call("GET", path).text
 fun download(key: String, part: String, source: String, range: LongRange? = null): ByteArray =
  call("GET", "/media/$key/$part?device=$source", extra = range?.let { mapOf("range" to "bytes=${it.first}-${it.last}") } ?: emptyMap()).body

 /** Uploads an already encrypted file, continuing from whatever the server holds. */
 fun upload(key: String, part: String, file: File, meta: String = "", progress: (Long, Long) -> Unit = { _, _ -> }) {
  val size = file.length()
  val path = "/media/$key/$part"
  val info = json("size" to size, "sha" to CloudCrypto.hex(CloudCrypto.sha256(file)), "meta" to meta).toByteArray()
  var failures = 0
  while (true) try {
   var state = call("PUT", path, info).text
   RandomAccessFile(file, "r").use { f ->
    while (!state.contains("\"done\":true")) {
     val offset = Regex("\"offset\":(\\d+)").find(state)?.groupValues?.get(1)?.toLong() ?: throw IOException("bad server reply")
     val chunk = ByteArray(minOf(1L shl 20, size - offset).toInt()).also { f.seek(offset); f.readFully(it) }
     state = call("PATCH", "$path?offset=$offset", chunk).text
     progress(offset + chunk.size, size)
    }
   }
   return
  } catch (e: ApiException) {
   // 409: a lost reply left our offset stale. 422: corrupted in transit. Both restart from PUT.
   if (e.status !in listOf(409, 422) || ++failures >= 3) throw e
   pause(500L shl failures)
  }
 }

 companion object {
  fun json(vararg fields: Pair<String, Any>) = fields.joinToString(",", "{", "}") { (k, v) ->
   "\"$k\":" + if (v is Number || v is Boolean) "$v" else "\"" + v.toString().flatMap { c ->
    when { c == '"' || c == '\\' -> "\\$c".toList(); c < ' ' -> "\\u%04x".format(c.code).toList(); else -> listOf(c) } }.joinToString("") + "\""
  }
 }
}
