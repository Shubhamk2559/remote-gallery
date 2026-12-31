package rga
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** [CloudApi] over the app's existing OkHttp client. */
class OkTransport : Transport {
 override fun send(method: String, url: String, headers: Map<String, String>, body: ByteArray?): Reply {
  val request = Request.Builder().url(url).method(method, body?.toRequestBody())
  headers.forEach { (k, v) -> request.header(k, v) }
  return http.newCall(request.build()).execute().use { Reply(it.code, it.body!!.bytes()) }
 }
}
