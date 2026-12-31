package rga
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import java.io.File
import java.io.IOException
import org.json.JSONObject

/** One source device's cloud gallery as seen from this phone. All functions block. */
class Remote(private val account: Account, val source: String) {
 private val ctx = account.ctx
 private val indexFile = File(ctx.filesDir, "index/$source.json")
 private val own = source == account.device

 private fun key(): ByteArray {
  if (own) return account.galleryKey()
  val peer = account.peer(source)
  if (peer != null && peer.optInt("canView") == 1 && !peer.isNull("wrapped")) {
   // Verified against the owner's signature and device id before it is stored.
   require(deviceId(peer.getString("pubkey")) == source) { "Wrong device key" }
   val k = CloudCrypto.unwrap(peer.getString("wrapped"), source, account.device, account.box(), CloudCrypto.publicKey(peer.getString("pubkey")))
   account.setSourceKey(source, k)
   return k
  }
  return account.sourceKey(source) ?: throw ApiException(403, "This device has not shared its gallery with you")
 }

 /** The listing saved on this phone, without any network access. */
 fun cached(): List<RemoteItem> = if (!indexFile.isFile) emptyList() else runCatching { RemoteIndex(JSONObject(indexFile.readText())).items(key()) }.getOrDefault(emptyList())

 /** Follows the server cursor page by page. */
 fun sync(page: (List<RemoteItem>) -> Unit) {
  val key = key()
  val index = RemoteIndex(if (indexFile.isFile) JSONObject(indexFile.readText()) else JSONObject())
  try {
   do {
    val more = index.apply(JSONObject(account.api().get("/media?device=$source&after=${index.after}")))
    indexFile.parentFile!!.mkdirs(); indexFile.writeText(index.data.toString())
    page(index.items(key))
   } while (more)
  } catch (e: ApiException) {
   if (e.status == 403) account.forgetSource(source)
   throw e
  }
 }

 fun open(item: String, part: String = "orig") = CloudObject(account.api(), source, item, part, key())

 fun thumbnail(item: String): File {
  val f = File(ctx.cacheDir, "thumbs/$source/$item")
  if (!f.isFile) { val b = open(item, "thumb").bytes(); f.parentFile!!.mkdirs(); val t = File(f.path + ".tmp"); t.writeBytes(b); t.renameTo(f) }
  return f
 }
 /** A full image kept only in the clearable cache. */
 fun view(item: String): File = Offline.file(ctx, source, item).takeIf { it.isFile }
  ?: File(ctx.cacheDir, "view/$source/$item").also { open(item).saveTo(it) }

 fun download(item: RemoteItem, progress: (Int) -> Unit) {
  val f = Offline.file(ctx, source, item.key)
  open(item.key).saveTo(f, progress)
  File(f.path + ".json").writeText(JSONObject().put("name", item.name).put("album", item.album).put("video", item.video).put("modified", item.modified).toString())
 }
}

/** Originals the user chose to keep. They survive cache clearing and revoked access. */
object Offline {
 fun file(ctx: Context, source: String, key: String) = File(ctx.filesDir, "offline/$source/$key")
 fun sources(ctx: Context): List<String> = File(ctx.filesDir, "offline").list()?.toList() ?: emptyList()
 fun items(ctx: Context, source: String): List<RemoteItem> = File(ctx.filesDir, "offline/$source").listFiles { f -> f.name.endsWith(".json") }.orEmpty().mapNotNull { j ->
  runCatching { val m = JSONObject(j.readText()); val f = File(j.path.removeSuffix(".json"))
   RemoteItem(f.name, m.getString("name"), m.getString("album"), m.getBoolean("video"), m.getLong("modified"), f.length()) }.getOrNull()
 }.sortedByDescending { it.modified }
 fun remove(ctx: Context, source: String, key: String) { file(ctx, source, key).delete(); File(file(ctx, source, key).path + ".json").delete() }

 /** Copies a downloaded file into the phone's own gallery. */
 fun export(ctx: Context, source: String, item: RemoteItem) {
  val values = ContentValues().apply { put("_display_name", item.name); put("is_pending", 1); put("relative_path", (if (item.video) "Movies" else "Pictures") + "/RemoteGallery") }
  val uri = ctx.contentResolver.insert(if (item.video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: throw IOException("Could not save")
  try {
   ctx.contentResolver.openOutputStream(uri)!!.use { out -> file(ctx, source, item.key).inputStream().use { it.copyTo(out) } }
   ctx.contentResolver.update(uri, ContentValues().apply { put("is_pending", 0) }, null, null)
  } catch (e: Exception) { ctx.contentResolver.delete(uri, null, null); throw e }
 }
}

/** Lets ExoPlayer seek in an encrypted cloud video, decrypting chunk by chunk in memory. */
class CloudSource(private val create: () -> CloudObject) : BaseDataSource(true) {
 private var obj: CloudObject? = null
 private var uri: Uri? = null
 private var position = 0L
 private var left = 0L
 private fun <T> io(f: () -> T): T = try { f() } catch (e: IOException) { throw e } catch (e: Exception) { throw IOException(e) }

 override fun open(dataSpec: DataSpec): Long {
  transferInitializing(dataSpec)
  val o = obj ?: io(create).also { obj = it }
  uri = dataSpec.uri; position = dataSpec.position
  if (position > o.length) throw IOException("Seek past end")
  left = if (dataSpec.length == C.LENGTH_UNSET.toLong()) o.length - position else minOf(dataSpec.length, o.length - position)
  transferStarted(dataSpec)
  return left
 }
 override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
  if (length == 0) return 0
  if (left == 0L) return C.RESULT_END_OF_INPUT
  val n = io { obj!!.read(position, buffer, offset, minOf(length.toLong(), left).toInt()) }
  if (n < 0) return C.RESULT_END_OF_INPUT
  position += n; left -= n; bytesTransferred(n)
  return n
 }
 override fun getUri() = uri
 override fun close() { if (uri != null) { uri = null; transferEnded() } }
}
