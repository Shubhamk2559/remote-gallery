package rga
import android.Manifest.permission.*
import android.app.NotificationManager
import android.content.*
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.*
import android.provider.*
import android.widget.ImageView
import android.widget.MediaController
import android.widget.VideoView
import androidx.activity.*
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.*
import kotlinx.coroutines.*
import okhttp3.*
import okio.ByteString
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.*
import java.io.*
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.ConcurrentHashMap

class Guest(val code: String, private val device: String) {
 private val link = Link(code, "guest")
 private val waiting = ConcurrentHashMap<Int, CompletableDeferred<Pair<JSONObject, ByteArray>>>()
 private var next = 0
 private val nonce = b64(random(16)); private var sid = ""
 var name = "Phone"
 var status by mutableStateOf("Connecting"); var items by mutableStateOf(listOf<JSONObject>())
 private val ws = link.open(object : WebSocketListener() {
  override fun onOpen(webSocket: WebSocket, response: Response) { status = "Waiting for approval"; link.send(webSocket, JSONObject().put("t", "hello").put("name", Build.MODEL).put("nonce", nonce).put("device", device)) }
  override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
   try { val m = link.read(bytes); val s = m.first.getString("sid")
    if (m.first.getString("t") == "approved") { if (sid.isEmpty() && s.startsWith(nonce)) { sid = s; name = m.first.optString("name", "Phone"); status = "Connected" } } else if (s == sid) waiting.remove(m.first.getInt("rid"))?.complete(m) }
   catch (e: Exception) { webSocket.close(1008, "bad data") }
  }
  override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = lost()
  override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = lost()
 })
 private fun lost() { status = "Disconnected"; items = emptyList(); waiting.values.forEach { it.cancel() } }
 fun close() { ws.close(1000, null) }
 suspend fun ask(t: String, o: JSONObject? = null, extra: JSONObject.() -> Unit = {}): Pair<JSONObject, ByteArray> {
  val d = CompletableDeferred<Pair<JSONObject, ByteArray>>()
  val rid = synchronized(this) { ++next }; waiting[rid] = d
  val q = JSONObject().put("t", t).put("rid", rid).put("sid", sid)
  o?.let { q.put("id", it.getLong("id")).put("video", it.getBoolean("video")) }
  q.extra(); link.send(ws, q)
  return withTimeout(30000) { d.await() }.also { if (it.first.has("error")) throw IOException("Not available") }
 }
 suspend fun copy(o: JSONObject, out: OutputStream, progress: (Long) -> Unit = {}) {
  var at = 0L
  do { var tries = 0; var r: Pair<JSONObject, ByteArray>? = null
   while (r == null) try { r = ask("get", o) { put("offset", at) } } catch (e: TimeoutCancellationException) { if (++tries == 3) throw IOException("Timed out") }
   val (h, b) = r; withContext(Dispatchers.IO) { out.write(b) }; at += b.size; progress(at * 100 / maxOf(1L, o.getLong("size"))) } while (!h.getBoolean("eof"))
 }
}

suspend fun Context.save(g: Guest, o: JSONObject, progress: (Long) -> Unit) {
 val v = o.getBoolean("video")
 val values = ContentValues().apply {
  put("_display_name", o.getString("name")); put("is_pending", 1); put("relative_path", (if (v) "Movies" else "Pictures") + "/RemoteGallery") }
 val uri = contentResolver.insert(if (v) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
 try { contentResolver.openOutputStream(uri)!!.use { g.copy(o, it, progress) }
  contentResolver.update(uri, ContentValues().apply { put("is_pending", 0) }, null, null) } catch (e: Exception) { contentResolver.delete(uri, null, null); throw e }
}

class Main : ComponentActivity() {
 override fun onCreate(b: Bundle?) {
  super.onCreate(b)
  setContent { MaterialTheme(if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) { Surface(Modifier.fillMaxSize()) { Box(Modifier.safeDrawingPadding()) { Home() } } } }
 }
}

@Composable fun Home() {
 val ctx = androidx.compose.ui.platform.LocalContext.current
 val prefs = remember { ctx.getSharedPreferences("p", 0) }
 var relay by remember { mutableStateOf(prefs.getString("relay", "wss://")!!) }
 var code by remember { mutableStateOf("") }
 var guest by remember { mutableStateOf<Guest?>(null) }
 var error by remember { mutableStateOf("") }
 fun join(c: String) { try { val id = prefs.getString("id", null) ?: b64(random(16)); guest = Guest(c, id); prefs.edit().putString("id", id).putString("code", c).apply(); error = "" } catch (e: Exception) { error = "Invalid code" } }
 var confirm by remember { mutableStateOf<String?>(null) }
 var saved by remember { mutableStateOf(prefs.getString("devices", null) ?: JSONObject().apply { prefs.getString("code", null)?.let { put(it, "Saved phone") } }.toString()) }
 fun store(change: JSONObject.() -> Unit) { saved = JSONObject(saved).apply(change).toString(); prefs.edit().putString("devices", saved).apply() }
 fun review(text: String) { if (codeHost(text) != null) { confirm = text.trim(); error = "" } else error = "This is not a Remote Gallery pairing code" }
 val scan = rememberLauncherForActivityResult(ScanContract()) { r -> r.contents?.let { review(it) } }
 val camera = rememberLauncherForActivityResult(RequestPermission()) { ok ->
  if (ok) scan.launch(ScanOptions().setCaptureActivity(Scan::class.java).setDesiredBarcodeFormats(ScanOptions.QR_CODE).setOrientationLocked(false).setBeepEnabled(false).setPrompt("Point at the pairing QR"))
  else error = "Camera denied. Paste the code below, or allow Camera in app settings."
 }
 val perms = rememberLauncherForActivityResult(RequestMultiplePermissions()) { r ->
  val media = r.any { it.value && it.key != POST_NOTIFICATIONS }
  if (media && ctx.getSystemService(NotificationManager::class.java).areNotificationsEnabled() && relay.trim().startsWith("wss://") && ("https://" + relay.trim().removePrefix("wss://")).toHttpUrlOrNull() != null) {
   prefs.edit().putString("relay", relay).apply(); error = ""
   ctx.startForegroundService(Intent(ctx, Share::class.java).setAction("start").putExtra("relay", relay.trim().trimEnd('/')))
  } else error = "Allow media and notifications, and enter a wss:// relay URL"
 }
 val current = guest
 LaunchedEffect(current?.status) { if (current != null && current.status == "Connected") store { put(current.code, current.name) } }
 confirm?.let { c -> AlertDialog(onDismissRequest = { confirm = null }, title = { Text("Connect to this phone?") },
  text = { Text("Relay: ${codeHost(c)}\nThe other phone must approve the request.") },
  confirmButton = { TextButton({ confirm = null; join(c) }) { Text("Connect") } },
  dismissButton = { TextButton({ confirm = null }) { Text("Cancel") } }) }
 if (current != null) Gallery(current) { current.close(); guest = null }
 else Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
  Text("Remote Gallery", style = MaterialTheme.typography.headlineMedium)
  if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
  Text("My devices", style = MaterialTheme.typography.titleMedium)
  val devices = JSONObject(saved)
  devices.keys().asSequence().toList().forEach { c ->
   Card(Modifier.fillMaxWidth()) { Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
    Column(Modifier.weight(1f)) { Text(devices.getString(c)); Text(codeHost(c) ?: "", style = MaterialTheme.typography.bodySmall) }
    TextButton({ join(c) }) { Text("Open") }
    TextButton({ store { remove(c) } }) { Text("Remove") }
   } }
  }
  Button({ camera.launch(CAMERA) }) { Text("Scan QR code") }
  OutlinedTextField(code, { code = it }, label = { Text("Or paste pairing code") }, modifier = Modifier.fillMaxWidth())
  TextButton({ review(code) }) { Text("Connect") }
  HorizontalDivider()
  Text("Share this phone: ${Host.status}", style = MaterialTheme.typography.titleMedium)
  if (Host.code.isEmpty()) {
   OutlinedTextField(relay, { relay = it }, label = { Text("Relay URL") }, modifier = Modifier.fillMaxWidth())
   Button({ perms.launch(if (Build.VERSION.SDK_INT >= 33) arrayOf(READ_MEDIA_IMAGES, READ_MEDIA_VIDEO, POST_NOTIFICATIONS) + (if (Build.VERSION.SDK_INT >= 34) arrayOf(READ_MEDIA_VISUAL_USER_SELECTED) else emptyArray()) else arrayOf(READ_EXTERNAL_STORAGE)) }) { Text("Create pairing QR") }
  } else {
   val qr = remember(Host.code) { BarcodeEncoder().encodeBitmap(Host.code, BarcodeFormat.QR_CODE, 600, 600) }
   Image(qr.asImageBitmap(), "Pairing QR", Modifier.size(240.dp))
   TextButton({ ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("code", Host.code)) }) { Text("Copy code (keep private)") }
   Host.pending?.let { Button({ ctx.startService(Intent(ctx, Share::class.java).setAction("approve")) }) { Text("Approve $it once") }
    OutlinedButton({ ctx.startService(Intent(ctx, Share::class.java).setAction("always")) }) { Text("Always allow (30 days)") } }
   OutlinedButton({ ctx.stopService(Intent(ctx, Share::class.java)) }) { Text("Disconnect and stop") }
  }
  TextButton({ ctx.startService(Intent(ctx, Share::class.java).setAction("forget")) }) { Text("Forget trusted device") }
  TextButton({ ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))) }) { Text("Manage or revoke permissions") }
 }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable fun Gallery(g: Guest, back: () -> Unit) {
 val ctx = androidx.compose.ui.platform.LocalContext.current
 val scope = rememberCoroutineScope()
 var search by remember { mutableStateOf("") }
 var album by remember { mutableStateOf<String?>(null) }
 var oldest by remember { mutableStateOf(false) }
 var open by remember { mutableStateOf<JSONObject?>(null) }
 var note by remember { mutableStateOf("") }
 val picked = remember { mutableStateListOf<JSONObject>() }
 fun download(list: List<JSONObject>) = scope.launch {
  var ok = 0
  list.forEachIndexed { i, m -> try { ctx.save(g, m) { note = "${i + 1}/${list.size}: $it%" }; ok++ } catch (e: Exception) {} }
  note = "Saved $ok of ${list.size}"
 }
 BackHandler { if (open != null) open = null else back() }
 LaunchedEffect(g.status) {
  if (g.status == "Connected") try { val a = JSONArray(String(g.ask("list").second)); g.items = List(a.length()) { a.getJSONObject(it) } }
  catch (e: Exception) { note = "Could not load. Reconnect." }
  else open = null
 }
 Column(Modifier.fillMaxSize()) {
  Row(verticalAlignment = Alignment.CenterVertically) { TextButton(back) { Text("Close") }; Text("${g.status} $note")
   if (picked.isNotEmpty()) TextButton({ download(picked.toList()); picked.clear() }) { Text("Save ${picked.size}") } }
  val o = open
  if (o != null) {
   val file by produceState<File?>(null, o) {
    val f = File(ctx.cacheDir, "view")
    try { f.outputStream().use { g.copy(o, it) }; value = f } catch (e: Exception) { note = "Transfer failed" }
   }
   Text("${o.getString("name")}\n${o.getLong("size") / 1024} KB, ${DateFormat.getDateInstance().format(Date(o.getLong("date") * 1000))}", Modifier.padding(12.dp))
   TextButton({ download(listOf(o)) }) { Text("Download") }
   val f = file
   if (f == null) CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
   else if (o.getBoolean("video")) AndroidView({ VideoView(it).apply { setVideoPath(f.path); setMediaController(MediaController(it)); start() } }, Modifier.weight(1f))
   else AndroidView({ ImageView(it).apply { setImageDrawable(android.graphics.ImageDecoder.decodeDrawable(android.graphics.ImageDecoder.createSource(f)) { d, info, _ ->
     d.setTargetSampleSize((maxOf(info.size.width, info.size.height) + 4095) / 4096) }) } }, Modifier.weight(1f).fillMaxWidth())
  } else {
   OutlinedTextField(search, { search = it }, label = { Text("Search") }, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp))
   LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    item { FilterChip(oldest, { oldest = !oldest }, { Text("Oldest first") }) }
    items(g.items.map { it.getString("album") }.distinct()) { a -> FilterChip(album == a, { album = if (album == a) null else a }, { Text(a) }) }
   }
   val shown = g.items.filter { (album == null || it.getString("album") == album) && it.getString("name").contains(search, true) }.let { if (oldest) it.asReversed() else it }
   LazyVerticalGrid(GridCells.Adaptive(110.dp), horizontalArrangement = Arrangement.spacedBy(2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
    items(shown, key = { "${it.getBoolean("video")}${it.getLong("id")}" }) { m ->
     val thumb by produceState<android.graphics.Bitmap?>(null, m) { try { val b = g.ask("thumb", m).second; value = BitmapFactory.decodeByteArray(b, 0, b.size) } catch (e: Exception) {} }
     Box(Modifier.aspectRatio(1f).combinedClickable(onClick = { if (picked.isEmpty()) open = m else if (!picked.remove(m)) picked.add(m) }, onLongClick = { if (m !in picked) picked.add(m) })) {
      thumb?.let { Image(it.asImageBitmap(), m.getString("name"), Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
      if (m in picked) Text("✓", Modifier.background(MaterialTheme.colorScheme.primary).padding(6.dp), color = MaterialTheme.colorScheme.onPrimary)
      if (m.getBoolean("video")) Text("▶ %d:%02d".format(m.getLong("ms") / 60000, m.getLong("ms") / 1000 % 60), Modifier.align(Alignment.BottomEnd).padding(4.dp), color = androidx.compose.ui.graphics.Color.White)
     }
    }
   }
  }
 }
}
