package rga
// Plain Kotlin rules for pairing, selection, sync and offline access. No Android imports, so all of it is unit tested.
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URI
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/** Invitation QR: `rgc1|https://server|invite|owner fingerprint`. Carries no key material. */
data class Invite(val server: String, val token: String, val ownerFingerprint: String) {
 fun encode() = "rgc1|$server|$token|${ownerFingerprint.replace(" ", "-")}"
 companion object {
  /** An https origin without path, query or user info, or null. */
  fun origin(s: String): String? = runCatching {
   val u = URI(s.trim().removeSuffix("/"))
   require(u.scheme == "https" && u.host != null && u.rawPath.isNullOrEmpty() && u.rawQuery == null && u.rawUserInfo == null && u.rawFragment == null)
   u.toString()
  }.getOrNull()
  fun parse(text: String): Invite? {
   val p = text.trim().split("|")
   if (p.size != 4 || p[0] != "rgc1" || !p[2].matches(Regex("[a-f0-9]{32}")) || !p[3].matches(Regex("(\\d{5}-){5}\\d{5}"))) return null
   return Invite(origin(p[1]) ?: return null, p[2], p[3].replace("-", " "))
  }
 }
}

/** The server derives a device id from its identity key, so a swapped key is detectable. */
fun deviceId(publicKey: String) = CloudCrypto.hex(CloudCrypto.sha256(publicKey.toByteArray())).take(32)

enum class Access { FULL, PARTIAL, NONE }
fun mediaAccess(sdk: Int, images: Boolean, videos: Boolean, selected: Boolean, legacy: Boolean) = when {
 sdk < 33 -> if (legacy) Access.FULL else Access.NONE
 images && videos -> Access.FULL
 images || videos || (sdk >= 34 && selected) -> Access.PARTIAL
 else -> Access.NONE
}

data class LocalItem(val id: Long, val video: Boolean, val name: String, val album: String, val size: Long, val modified: Long) {
 val ref get() = (if (video) "v" else "i") + id
 val stamp get() = "$size:$modified"
}

/** Whole albums (including files added later) plus single items, minus single items the user unticked. */
data class Selection(val albums: Set<String> = emptySet(), val items: Set<String> = emptySet(), val excluded: Set<String> = emptySet()) {
 fun has(album: String, ref: String) = ref !in excluded && (album in albums || ref in items)
 fun toggle(i: LocalItem): Selection = when {
  has(i.album, i.ref) -> copy(items = items - i.ref, excluded = if (i.album in albums) excluded + i.ref else excluded)
  i.album in albums -> copy(excluded = excluded - i.ref)
  else -> copy(items = items + i.ref, excluded = excluded - i.ref)
 }
 fun setAlbum(album: String, on: Boolean, all: List<LocalItem>): Selection {
  val refs = all.filter { it.album == album }.map { it.ref }.toSet()
  return Selection(if (on) albums + album else albums - album, items - refs, excluded - refs)
 }
 fun count(all: List<LocalItem>) = all.count { has(it.album, it.ref) }
 fun json() = JSONObject().put("albums", JSONArray().also { a -> albums.forEach { a.put(it) } })
  .put("items", JSONArray().also { a -> items.forEach { a.put(it) } }).put("excluded", JSONArray().also { a -> excluded.forEach { a.put(it) } })
 companion object {
  private fun set(o: JSONObject, k: String) = o.optJSONArray(k)?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } ?: emptySet()
  fun from(o: JSONObject) = Selection(set(o, "albums"), set(o, "items"), set(o, "excluded"))
 }
}

/** What has been uploaded and what failed. [save] is called after every change so a killed worker loses nothing. */
class SyncState(val data: JSONObject, private val save: (String) -> Unit) {
 private fun map(k: String) = data.optJSONObject(k) ?: JSONObject().also { data.put(k, it) }
 val uploaded get() = map("uploaded")
 val failed get() = map("failed")
 val history get() = data.optJSONArray("history") ?: JSONArray().also { data.put("history", it) }
 val lastSuccess get() = data.optLong("lastSuccess")
 @Synchronized fun change(f: SyncState.() -> Unit) { f(); save(data.toString()) }
 fun record(text: String, now: Long) {
  val old = history
  val next = JSONArray().put(JSONObject().put("at", now).put("text", text))
  for (i in 0 until minOf(old.length(), 49)) next.put(old.getJSONObject(i))
  data.put("history", next)
 }
 fun keys(): List<String> = uploaded.keys().asSequence().map { uploaded.getJSONObject(it).getString("key") }.distinct().toList()
}

interface Phone {
 /** Null when media permission is missing. */
 fun items(): List<LocalItem>?
 fun original(item: LocalItem, into: File)
 fun thumbnail(item: LocalItem, into: File)
}

enum class Outcome { DONE, STOPPED, NO_PERMISSION, REVOKED, QUOTA, RETRY }
private class Stopped : RuntimeException()

class SyncEngine(private val api: CloudApi, private val galleryKey: ByteArray, private val epoch: Int, private val phone: Phone,
                 private val state: SyncState, private val work: File, private val allowed: () -> Boolean,
                 private val progress: (String, Int, Int, Int) -> Unit = { _, _, _, _ -> }, private val now: () -> Long = { System.currentTimeMillis() }) {
 private fun check() { if (!allowed()) throw Stopped() }

 fun run(selection: Selection): Outcome = try { sync(selection) }
  catch (e: Stopped) { Outcome.STOPPED }
  catch (e: ApiException) { outcome(e) ?: Outcome.RETRY }
  catch (e: IOException) { Outcome.RETRY }
  finally { work.deleteRecursively() }

 private fun outcome(e: ApiException) = when (e.status) { 401, 403 -> Outcome.REVOKED; 507 -> Outcome.QUOTA; else -> null }

 /** Removes the cloud copy unless another selected file has identical content. */
 private fun forget(ref: String) {
  val key = state.uploaded.getJSONObject(ref).getString("key")
  val shared = state.uploaded.keys().asSequence().any { it != ref && state.uploaded.getJSONObject(it).getString("key") == key }
  if (!shared) api.call("DELETE", "/media/$key")
  state.change { uploaded.remove(ref) }
 }

 private fun sync(selection: Selection): Outcome {
  check()
  val items = phone.items() ?: return Outcome.NO_PERMISSION
  // Only deselection removes cloud copies. Files that merely became invisible or were deleted locally are kept.
  state.uploaded.keys().asSequence().toList()
   .filter { !selection.has(state.uploaded.getJSONObject(it).getString("album"), it) }.forEach { check(); forget(it) }
  val queue = items.filter { selection.has(it.album, it.ref) && state.uploaded.optJSONObject(it.ref)?.optString("stamp") != it.stamp }
  state.change { data.put("failed", JSONObject()) }
  var sent = 0; var retry = false
  queue.forEachIndexed { index, item ->
   check()
   progress(item.name, index, queue.size, 0)
   try { send(item) { progress(item.name, index, queue.size, it) }; sent++ }
   catch (e: Stopped) { throw e }
   catch (e: Exception) {
    if (e is ApiException && outcome(e) != null) throw e
    retry = retry || e is IOException
    state.change { failed.put(item.ref, JSONObject().put("name", item.name).put("error", e.message ?: "failed")) }
   }
  }
  val failures = state.failed.length()
  state.change {
   if (failures == 0) data.put("lastSuccess", now())
   if (sent > 0 || failures > 0) record("Uploaded $sent, failed $failures", now())
  }
  return if (retry) Outcome.RETRY else Outcome.DONE
 }

 private fun send(item: LocalItem, percent: (Int) -> Unit) {
  work.mkdirs()
  val plain = File(work, "plain"); val thumb = File(work, "thumb"); val sealed = File(work, "sealed")
  try {
   phone.original(item, plain)
   val key = CloudCrypto.mediaKey(galleryKey, plain)
   val known = state.uploaded.keys().asSequence().any { state.uploaded.getJSONObject(it).getString("key") == key }
   if (!known) {
    val meta = JSONObject().put("name", item.name.take(200)).put("album", item.album.take(200)).put("video", item.video).put("modified", item.modified).toString()
    val sealedMeta = CloudCrypto.sealText(galleryKey, epoch, "$key/meta", meta, work)
    phone.thumbnail(item, thumb)
    for ((part, source) in listOf("thumb" to thumb, "orig" to plain)) {
     check()
     sealed.outputStream().use { CloudCrypto.encrypt(galleryKey, epoch, "$key/$part", source, it) }
     api.upload(key, part, sealed, sealedMeta) { done, size -> check(); if (part == "orig") percent((done * 100 / size).toInt()) }
    }
   }
   val old = state.uploaded.optJSONObject(item.ref)?.getString("key")
   if (old != null && old != key) forget(item.ref)
   state.change { uploaded.put(item.ref, JSONObject().put("key", key).put("stamp", item.stamp).put("album", item.album)) }
  } finally { plain.delete(); thumb.delete(); sealed.delete() }
 }
}

data class RemoteItem(val key: String, val name: String, val album: String, val video: Boolean, val modified: Long, val size: Long)

/** Cached listing of one source device. Holds only encrypted metadata; follows the server cursor. */
class RemoteIndex(val data: JSONObject = JSONObject()) {
 val after get() = data.optLong("after")
 private val entries get() = data.optJSONObject("items") ?: JSONObject().also { data.put("items", it) }
 /** Applies one page. Returns false once there is nothing newer. */
 fun apply(page: JSONObject): Boolean {
  val rows = page.getJSONArray("items")
  for (i in 0 until rows.length()) {
   val r = rows.getJSONObject(i); val key = r.getString("key"); val part = r.getString("part")
   val e = entries.optJSONObject(key) ?: JSONObject()
   if (r.optInt("deleted") == 1) e.remove(part) else {
    e.put(part, r.getLong("size"))
    if (!r.isNull("meta")) e.put("meta", r.getString("meta"))
   }
   if (e.has("thumb") || e.has("orig")) entries.put(key, e) else entries.remove(key)
  }
  if (page.isNull("next")) return false
  data.put("after", page.getLong("next"))
  return rows.length() > 0
 }
 /** Only items whose original is fully uploaded count as available. */
 fun items(galleryKey: ByteArray): List<RemoteItem> = entries.keys().asSequence().toList().mapNotNull { key ->
  val e = entries.getJSONObject(key)
  if (!e.has("orig")) null else runCatching {
   val m = JSONObject(CloudCrypto.openText(galleryKey, "$key/meta", e.getString("meta")))
   RemoteItem(key, m.getString("name"), m.getString("album"), m.getBoolean("video"), m.getLong("modified"), e.getLong("orig"))
  }.getOrNull()
 }.sortedByDescending { it.modified }
}

/** Decrypting random access over one cloud object, fetching one 256 KiB chunk at a time. */
class CloudObject(private val api: CloudApi, private val source: String, private val key: String, private val part: String, galleryKey: ByteArray) {
 private val reader = CloudCrypto.Reader(galleryKey, "$key/$part", api.download(key, part, source, 0L until CloudCrypto.HEADER))
 val length = reader.length
 private var index = -1L
 private var chunk = ByteArray(0)
 private fun load(i: Long): ByteArray {
  if (i != index) { chunk = reader.open(i, api.download(key, part, source, reader.range(i))); index = i }
  return chunk
 }
 fun read(position: Long, into: ByteArray, offset: Int, wanted: Int): Int {
  if (position >= length) return -1
  val c = load(position / CloudCrypto.CHUNK); val from = (position % CloudCrypto.CHUNK).toInt()
  val n = minOf(wanted, c.size - from)
  c.copyInto(into, offset, from, from + n)
  return n
 }
 fun bytes(): ByteArray = ByteArrayOutputStream().also { o -> for (i in 0 until reader.count) o.write(load(i)) }.toByteArray()
 /** Writes the decrypted file, continuing a partial download at the last whole chunk. */
 fun saveTo(target: File, progress: (Int) -> Unit = {}) {
  if (target.isFile && target.length() == length) return
  val partial = File(target.path + ".part"); partial.parentFile?.mkdirs()
  RandomAccessFile(partial, "rw").use { f ->
   var i = minOf(f.length(), length) / CloudCrypto.CHUNK
   f.setLength(i * CloudCrypto.CHUNK); f.seek(i * CloudCrypto.CHUNK)
   while (i < reader.count) { f.write(load(i)); i++; progress((i * 100 / reader.count).toInt()) }
  }
  if (partial.length() != length || !partial.renameTo(target)) throw IOException("download incomplete")
 }
}
