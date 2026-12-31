package rga
import android.app.*
import android.content.*
import android.graphics.Bitmap
import android.os.*
import android.provider.MediaStore
import android.util.Size
import androidx.compose.runtime.*
import okhttp3.*
import okio.ByteString
import org.json.*
import java.io.*
import java.nio.ByteBuffer

object Host { var code by mutableStateOf(""); var status by mutableStateOf("Off"); var pending by mutableStateOf<String?>(null) }

fun mediaUri(id: Long, video: Boolean) = ContentUris.withAppendedId(
 if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)

class Share : Service() {
 private var link: Link? = null
 private var sid = ""; private var last = 0; private var deadline = 0L
 private val expire = Runnable { stopSelf() }
 private fun expireIn(ms: Long) { deadline = SystemClock.elapsedRealtime() + ms; main.removeCallbacks(expire); main.postDelayed(expire, ms) }
 private fun expired() = SystemClock.elapsedRealtime() > deadline
 override fun onTimeout(startId: Int, fgsType: Int) = stopSelf()
 private var ws: WebSocket? = null
 @Volatile private var approved = false
 private val main = Handler(Looper.getMainLooper())
 override fun onBind(i: Intent?): IBinder? = null

 override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
  when (i?.action) {
   "start" -> {
    Host.code = "${i.getStringExtra("relay")}|${b64(random(16))}|${b64(random(32))}"
    notice("Starting"); try { link = Link(Host.code, "host"); expireIn(300_000); notice("Waiting for a device"); connect() } catch (e: Exception) { android.widget.Toast.makeText(this, "Error: ${e.message}", 1).show(); stopSelf() }
   }
   "approve" -> if (Host.pending != null && !expired()) {
    sid += b64(random(16)); last = 0; expireIn(3_600_000)
    approved = true; notice("REMOTE ACCESS ACTIVE: ${Host.pending}"); Host.pending = null
    ws?.let { link?.send(it, JSONObject().put("t", "approved").put("sid", sid)) }
   }
   else -> stopSelf()
  }
  return START_NOT_STICKY
 }

 private fun action(a: String) = Notification.Action.Builder(null, a.replaceFirstChar { it.uppercase() },
  PendingIntent.getService(this, a.hashCode(), Intent(this, Share::class.java).setAction(a), PendingIntent.FLAG_IMMUTABLE)).build()

 private fun notice(text: String) {
  Host.status = text
  getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("s", "Sharing", NotificationManager.IMPORTANCE_HIGH))
  val n = Notification.Builder(this, "s").setSmallIcon(android.R.drawable.ic_menu_gallery).setContentTitle("Remote Gallery")
   .setContentText(text).setOngoing(true).addAction(action("stop"))
  if (Host.pending != null) n.addAction(action("approve"))
  startForeground(1, n.build())
 }

 private fun connect() {
  ws = link?.open(object : WebSocketListener() {
   override fun onMessage(webSocket: WebSocket, text: String) { main.post { if (text == "left" && ws == webSocket) reset() } }
   override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
    try {
     val (h, _) = link!!.read(bytes)
     if (expired()) main.post { stopSelf() }
     else if (h.getString("t") == "hello") main.post { if (approved || Host.pending != null) return@post; sid = h.getString("nonce"); Host.pending = h.getString("name").take(40); notice("Approve ${Host.pending}?") }
     else if (approved && h.optString("sid") == sid && h.getInt("rid") > last) { last = h.getInt("rid"); serve(webSocket, h) }
    } catch (e: Exception) { webSocket.close(1008, "bad request") }
   }
   override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = retry(webSocket)
   override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = retry(webSocket)
  })
 }
 private fun retry(old: WebSocket) { main.postDelayed({ if (ws == old) { reset(); connect() } }, 3000) }
 private fun reset() { approved = false; Host.pending = null; notice("Waiting for a device") }

 private fun serve(s: WebSocket, h: JSONObject) {
  val reply = JSONObject().put("t", "res").put("rid", h.getInt("rid")).put("sid", sid)
  var body = ByteArray(0)
  try {
   val uri = mediaUri(h.optLong("id"), h.optBoolean("video"))
   when (h.getString("t")) {
    "list" -> body = list().toString().toByteArray()
    "thumb" -> body = ByteArrayOutputStream().also { contentResolver.loadThumbnail(uri, Size(320, 320), null).compress(Bitmap.CompressFormat.JPEG, 75, it) }.toByteArray()
    "get" -> contentResolver.openFileDescriptor(uri, "r")!!.use { fd ->
     val c = FileInputStream(fd.fileDescriptor).channel.position(h.getLong("offset"))
     val buf = ByteBuffer.allocate(262144)
     while (buf.hasRemaining() && c.read(buf) >= 0) {}
     body = buf.array().copyOf(buf.position()); reply.put("eof", buf.hasRemaining())
    }
   }
  } catch (e: Exception) { reply.put("error", "Not available") }
  if (approved && s == ws) link?.send(s, reply, body)
 }

 private fun list(): JSONArray {
  val out = JSONArray()
  contentResolver.query(MediaStore.Files.getContentUri("external"),
   arrayOf("_id", "_display_name", "_size", "date_added", "media_type", "duration", "bucket_display_name"),
   "media_type IN (1,3)", null, "date_added DESC")?.use { c ->
   while (c.moveToNext() && out.length() < 5000) out.put(JSONObject().put("id", c.getLong(0)).put("name", c.getString(1) ?: "file")
    .put("size", c.getLong(2)).put("date", c.getLong(3)).put("video", c.getInt(4) == 3).put("ms", c.getLong(5)).put("album", c.getString(6) ?: "Other"))
  }
  return out
 }

 override fun onDestroy() { main.removeCallbacksAndMessages(null); approved = false; val s = ws; ws = null; s?.close(1000, "stopped"); Host.code = ""; Host.pending = null; Host.status = "Off" }
}
