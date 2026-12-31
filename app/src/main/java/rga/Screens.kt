package rga
import android.Manifest.permission.CAMERA
import android.graphics.Bitmap
import android.util.Size
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject

private fun time(at: Long) = if (at == 0L) "never" else DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(at))

@Composable private fun LocalThumb(item: LocalItem, modifier: Modifier) {
 val ctx = LocalContext.current
 val bitmap by produceState<Bitmap?>(null, item.ref) {
  value = withContext(Dispatchers.IO) { runCatching { ctx.contentResolver.loadThumbnail(mediaUri(item.id, item.video), Size(320, 320), null) }.getOrNull() }
 }
 val b = bitmap
 if (b == null) Skeleton(modifier) else Image(b.asImageBitmap(), item.name, modifier, contentScale = ContentScale.Crop)
}

@Composable private fun Dashboard(ui: Ui) {
 val account = ui.account
 val devices = remember(ui.tick) { account.devices() }
 val state = remember(ui.tick, SyncStatus.done) { account.syncSnapshot() }
 val selection = remember(ui.tick) { account.selection }
 Card(Modifier.fillMaxWidth()) {
  Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
   if (account.status != "active") Text(if (account.status == "pending") "Waiting for the owner to approve this phone" else "Not connected to a group. Open Devices to start.")
   else {
    Text("${account.group}: ${devices.count { it.getString("status") == "active" }} devices, ${devices.count { it.getString("status") == "pending" }} pending")
    Text("Shared: ${selection.albums.size} albums, ${selection.items.size} single items")
    Text("Cloud storage: ${bytesText(devices.sumOf { it.optLong("bytes") })} of ${bytesText(account.me.optLong("quota"))}")
    Text(if (SyncStatus.running) "Uploading ${SyncStatus.done + 1} of ${SyncStatus.total}" else if (account.sharing) "Sharing on. Last sync: ${time(state.lastSuccess)}" else "Sharing is off")
    for (i in 0 until minOf(2, state.history.length())) state.history.getJSONObject(i).let { Text("${time(it.getLong("at"))}: ${it.getString("text")}", style = MaterialTheme.typography.bodySmall) }
   }
  }
 }
}

@Composable fun GalleryTab(ui: Ui) {
 val ctx = LocalContext.current
 val account = ui.account
 val access = remember(ui.tick) { ctx.mediaAccess() }
 val permission = rememberLauncherForActivityResult(RequestMultiplePermissions()) { ui.tick++ }
 val library by produceState<List<LocalItem>?>(null, ui.tick) { value = if (access == Access.NONE) emptyList() else withContext(Dispatchers.IO) { runCatching { ctx.deviceMedia() }.getOrDefault(emptyList()) } }
 var album by remember { mutableStateOf<String?>(null) }
 val selection = remember(ui.tick) { account.selection }
 val state = remember(ui.tick, SyncStatus.done) { account.syncSnapshot() }
 fun select(s: Selection) { account.selection = s; ui.tick++ }
 BackHandler(album != null) { album = null }
 val all = library
 LazyVerticalGrid(GridCells.Adaptive(if (album == null) 150.dp else 108.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp),
  horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
  item(span = { GridItemSpan(maxLineSpan) }) {
   Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Text(album ?: "Gallery", style = MaterialTheme.typography.headlineMedium)
    if (album == null) Dashboard(ui)
    if (access == Access.NONE) Empty("Choose what this app can see", "Photos are read so you can pick what to share. Nothing is uploaded until you start sharing.", "Allow access") { permission.launch(mediaPermissions()) }
    else {
     if (access == Access.PARTIAL) OutlinedButton({ permission.launch(mediaPermissions()) }) { Text("Only some items are visible. Change") }
     if (all != null) Text("${selection.count(all)} of ${all.size} visible items selected. Unticked items are removed from the cloud at the next sync.", style = MaterialTheme.typography.bodySmall)
     Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      if (all != null) {
       val names = if (album == null) all.map { it.album }.distinct() else listOf(album!!)
       TextButton({ select(names.fold(selection) { s, n -> s.setAlbum(n, true, all) }) }) { Text("Select all") }
       TextButton({ select(if (album == null) Selection() else selection.setAlbum(album!!, false, all)) }) { Text("Deselect all") }
      }
     }
     if (account.status == "active") {
      if (!account.sharing) Button({
       ui.ask("Start sharing?", "Selected photos and videos, including ones later added to selected albums, will be encrypted and uploaded. Each viewer still needs your approval in Devices.", "Start") {
        account.sharing = true; account.paused = false; Sync.now(ctx); Sync.schedule(ctx); ui.tick++
       }
      }, enabled = all != null && selection.count(all) > 0) { Text("Start sharing") }
      else Button({ Sync.now(ctx); ui.tick++ }) { Text("Sync selection now") }
     }
    }
    if (all == null) Skeleton(Modifier.fillMaxWidth().height(120.dp))
    else if (all.isEmpty() && access != Access.NONE) Empty("No photos or videos", "Nothing visible to this app yet.")
   }
  }
  if (all != null && album == null) items(all.groupBy { it.album }.toList(), key = { it.first }) { (name, list) ->
   Column {
    Box(Modifier.aspectRatio(1f).clickable { album = name }) { LocalThumb(list.first(), Modifier.fillMaxSize()) }
    Row(verticalAlignment = Alignment.CenterVertically) {
     Checkbox(name in selection.albums, { select(selection.setAlbum(name, it, all)) })
     Column { Text(name, maxLines = 1); Text("${list.size} items", style = MaterialTheme.typography.bodySmall) }
    }
   }
  }
  if (all != null && album != null) items(all.filter { it.album == album }, key = { it.ref }) { item ->
   val on = selection.has(item.album, item.ref)
   val uploaded = state.uploaded.optJSONObject(item.ref)?.optString("stamp") == item.stamp
   Box(Modifier.aspectRatio(1f).clickable { select(selection.toggle(item)) }) {
    LocalThumb(item, Modifier.fillMaxSize())
    Checkbox(on, { select(selection.toggle(item)) }, Modifier.align(Alignment.TopEnd))
    val label = when { state.failed.has(item.ref) -> "Upload failed"; uploaded -> "In cloud"; on && account.sharing -> "Pending"; item.video -> "Video"; else -> "" }
    if (label.isNotEmpty()) Surface(Modifier.align(Alignment.BottomStart)) { Text(label, Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.labelSmall) }
   }
  }
 }
}

private val thumbnails = Semaphore(4)

@OptIn(ExperimentalFoundationApi::class)
@Composable fun CloudTab(ui: Ui) {
 val ctx = LocalContext.current
 val account = ui.account
 val scope = rememberCoroutineScope()
 val devices = remember(ui.tick) { account.devices() }
 val shared = devices.filter { it.optInt("canView") == 1 || (it.getString("id") == account.device && account.hasGalleryKey) }.map { it.getString("id") }
 val sources = remember(ui.tick) { (shared + Offline.sources(ctx)).distinct() }
 var chosen by remember { mutableStateOf<String?>(null) }
 val source = chosen?.takeIf { it in sources } ?: sources.firstOrNull()
 var remote by remember { mutableStateOf(listOf<RemoteItem>()) }
 var loading by remember { mutableStateOf(false) }
 var albumName by remember { mutableStateOf<String?>(null) }
 var open by remember { mutableStateOf<RemoteItem?>(null) }
 var reload by remember { mutableIntStateOf(0) }
 val picked = remember { mutableStateListOf<String>() }
 val progress = remember { mutableStateMapOf<String, Int>() }
 val failed = remember { mutableStateListOf<String>() }
 val offline = remember(source, ui.tick, progress.size) { if (source == null) emptyList() else Offline.items(ctx, source) }
 val kept = offline.map { it.key }.toSet()
 val revoked = source != null && source !in shared

 LaunchedEffect(source, reload, revoked) {
  remote = emptyList(); picked.clear(); open = null
  if (source == null || revoked) return@LaunchedEffect
  loading = true
  try {
   withContext(Dispatchers.IO) {
    val r = Remote(account, source)
    val saved = r.cached(); withContext(Dispatchers.Main) { remote = saved }
    if (ctx.online()) r.sync { page -> scope.launch { remote = page } }
   }
  } catch (e: CancellationException) { throw e } catch (e: Exception) {
   ui.error = e.message ?: "Could not load"
   if (e is ApiException && e.status == 403) { remote = emptyList(); ui.io { account.refresh() } }
  } finally { loading = false }
 }

 val all = (remote + offline.filter { o -> remote.none { it.key == o.key } })
 val shown = all.filter { albumName == null || it.album == albumName }
 fun download(list: List<RemoteItem>) {
  val s = source ?: return
  scope.launch {
   for (item in list) {
    failed.remove(item.key); progress[item.key] = 0
    try { withContext(Dispatchers.IO) { Remote(account, s).download(item) { p -> scope.launch { progress[item.key] = p } } } }
    catch (e: CancellationException) { throw e } catch (e: Exception) { failed.add(item.key); ui.error = e.message ?: "Download failed" }
    progress.remove(item.key)
   }
   ui.tick++
  }
 }

 val current = open
 if (current != null && source != null) {
  BackHandler { open = null }
  Viewer(ui, source, current, current.key in kept, progress[current.key], { download(listOf(current)) }) { open = null }
  return
 }
 LazyVerticalGrid(GridCells.Adaptive(108.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp),
  horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
  item(span = { GridItemSpan(maxLineSpan) }) {
   Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Text("Cloud", style = MaterialTheme.typography.headlineMedium)
    if (source == null) Empty("No shared galleries", "When a device approves you, its synced photos appear here.")
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
     items(sources) { id ->
      val name = if (id == account.device) "This phone" else devices.firstOrNull { it.getString("id") == id }?.getString("name") ?: "Removed device"
      FilterChip(id == source, { chosen = id; albumName = null }, { Text(name) })
     }
    }
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
     items(all.map { it.album }.distinct()) { a -> FilterChip(a == albumName, { albumName = if (a == albumName) null else a }, { Text(a) }) }
    }
    if (revoked) Text("Access revoked or unavailable. Only files you downloaded are shown.", color = MaterialTheme.colorScheme.error)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
     if (source != null && !revoked) TextButton({ reload++ }) { Text("Refresh") }
     if (picked.isNotEmpty()) {
      Button({ download(shown.filter { it.key in picked }); picked.clear() }) { Text("Download ${picked.size}") }
      TextButton({ picked.clear() }) { Text("Clear") }
     }
    }
    if (source != null && !loading && all.isEmpty()) Empty("Nothing here yet", "Only fully uploaded items appear.")
   }
  }
  if (loading && all.isEmpty()) items(12) { Skeleton(Modifier.aspectRatio(1f)) }
  items(shown, key = { it.key }) { item ->
   val thumb by produceState<File?>(null, source, item.key) {
    value = withContext(Dispatchers.IO) { if (revoked) null else runCatching { thumbnails.withPermit { Remote(account, source!!).thumbnail(item.key) } }.getOrNull() }
   }
   Box(Modifier.aspectRatio(1f).background(MaterialTheme.colorScheme.surfaceVariant).combinedClickable(
    onClick = { if (picked.isEmpty()) open = item else if (!picked.remove(item.key)) picked.add(item.key) },
    onLongClick = { if (item.key !in picked) picked.add(item.key) })) {
    val model = thumb ?: if (item.key in kept && !item.video) Offline.file(ctx, source!!, item.key) else null
    if (model != null) AsyncImage(model, item.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) else Text(item.name, Modifier.align(Alignment.Center).padding(4.dp), maxLines = 2)
    val label = progress[item.key]?.let { "$it%" } ?: when { item.key in failed -> "Failed"; item.key in kept && revoked -> "Offline, revoked"; item.key in kept -> "Offline"; else -> "Cloud" }
    Surface(Modifier.align(Alignment.BottomStart)) { Text((if (item.video) "Video, " else "") + label, Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.labelSmall) }
    if (item.key in picked) Checkbox(true, { picked.remove(item.key) }, Modifier.align(Alignment.TopEnd))
    if (item.key in failed) TextButton({ download(listOf(item)) }, Modifier.align(Alignment.Center)) { Text("Retry") }
   }
  }
 }
}

@Composable private fun Viewer(ui: Ui, source: String, item: RemoteItem, kept: Boolean, progress: Int?, download: () -> Unit, back: () -> Unit) {
 val ctx = LocalContext.current
 var failure by remember { mutableStateOf("") }
 Column(Modifier.fillMaxSize()) {
  Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
   TextButton(back) { Text("Back") }
   Column(Modifier.weight(1f)) { Text(item.name, maxLines = 1); Text("${item.album}, ${bytesText(item.size)}", style = MaterialTheme.typography.bodySmall) }
   if (progress != null) Text("$progress%")
   else if (!kept) TextButton(download) { Text("Download") }
   else {
    TextButton({ ui.io { Offline.export(ctx, source, item) } }) { Text("Save to phone") }
    TextButton({ Offline.remove(ctx, source, item.key); ui.tick++; back() }) { Text("Remove") }
   }
  }
  if (failure.isNotEmpty()) Banner(failure, true)
  if (item.video) Video(ui, source, item, kept) { failure = it }
  else {
   val file by produceState<File?>(null, item.key) {
    value = withContext(Dispatchers.IO) { try { Remote(ui.account, source).view(item.key) } catch (e: Exception) { failure = e.message ?: "Could not open"; null } }
   }
   var zoom by remember { mutableStateOf(false) }
   val f = file
   if (f == null) { if (failure.isEmpty()) Skeleton(Modifier.fillMaxWidth().weight(1f)) }
   else AsyncImage(f, item.name, Modifier.fillMaxWidth().weight(1f).clickable { zoom = !zoom }, contentScale = if (zoom) ContentScale.Crop else ContentScale.Fit)
  }
 }
}

@Composable private fun Video(ui: Ui, source: String, item: RemoteItem, kept: Boolean, failed: (String) -> Unit) {
 val ctx = LocalContext.current
 // Keyed on the video only: downloading during playback must not restart it.
 val player = remember(source, item.key) {
  ExoPlayer.Builder(ctx).build().apply {
   if (kept) setMediaItem(MediaItem.fromUri(android.net.Uri.fromFile(Offline.file(ctx, source, item.key))))
   else {
    val factory = DataSource.Factory { CloudSource { Remote(ui.account, source).open(item.key) } }
    setMediaSource(ProgressiveMediaSource.Factory(factory).createMediaSource(MediaItem.fromUri("rg://video/${item.key}")))
   }
   addListener(object : Player.Listener { override fun onPlayerError(error: PlaybackException) = failed("Playback failed: ${error.errorCodeName}") })
   prepare(); playWhenReady = true
  }
 }
 DisposableEffect(player) { onDispose { player.release() } }
 AndroidView({ PlayerView(it).apply { this.player = player; layoutParams = ViewGroup.LayoutParams(-1, -1) } }, Modifier.fillMaxSize(), update = { it.player = player })
}

@Composable fun DevicesTab(ui: Ui) {
 val ctx = LocalContext.current
 val account = ui.account
 ui.tick
 var url by remember { mutableStateOf("https://") }
 var secret by remember { mutableStateOf("") }
 var code by remember { mutableStateOf("") }
 var details by remember { mutableStateOf<JSONObject?>(null) }
 fun review(text: String) {
  val invite = Invite.parse(text)
  if (invite == null) ui.error = "Not a Remote Gallery invitation"
  else ui.ask("Ask to join?", "Server: ${invite.server}\nOwner key: ${invite.ownerFingerprint}\n\nThe owner must approve this phone.", "Send request") { ui.io { account.join(invite); account.refresh() } }
 }
 val scan = rememberLauncherForActivityResult(ScanContract()) { r -> r.contents?.let { review(it) } }
 val camera = rememberLauncherForActivityResult(RequestPermission()) { ok ->
  if (ok) scan.launch(ScanOptions().setCaptureActivity(Scan::class.java).setDesiredBarcodeFormats(ScanOptions.QR_CODE).setOrientationLocked(false).setBeepEnabled(false).setPrompt("Point at the invitation QR"))
  else ui.error = "Camera denied. Paste the invitation instead."
 }
 Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
  Text("Devices", style = MaterialTheme.typography.headlineMedium)
  when (account.status) {
   "" -> {
    Text("Join a group", style = MaterialTheme.typography.titleMedium)
    Button({ camera.launch(CAMERA) }) { Text("Scan invitation QR") }
    OutlinedTextField(code, { code = it }, label = { Text("Or paste the invitation") }, modifier = Modifier.fillMaxWidth())
    TextButton({ review(code) }) { Text("Continue") }
    HorizontalDivider()
    Text("Create the NURTURE group", style = MaterialTheme.typography.titleMedium)
    OutlinedTextField(url, { url = it }, label = { Text("Server address") }, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(secret, { secret = it }, label = { Text("Server setup secret") }, visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
    Button({ ui.io { account.createGroup(url, secret); account.refresh() } }, enabled = !ui.busy) { Text("Create group") }
   }
   "pending" -> {
    Text("Waiting for approval", style = MaterialTheme.typography.titleMedium)
    Text("Ask the owner to approve this phone and check that they see this key:")
    Text(account.fingerprint, style = MaterialTheme.typography.titleLarge)
    Button({ ui.io { account.refresh() } }) { Text("Check again") }
    TextButton({ ui.io { account.api().call("DELETE", "/devices/${account.device}"); account.reset() } }) { Text("Withdraw request") }
   }
   else -> {
    val devices = account.devices()
    val invite = account.me.optString("invite").takeIf { !account.me.isNull("invite") && it.isNotEmpty() }
    Text("${account.group}. This phone's key: ${account.fingerprint}", style = MaterialTheme.typography.bodySmall)
    TextButton({ ui.io { account.refresh() } }) { Text("Refresh") }
    if (invite != null) {
     val text = Invite(account.server, invite, account.ownerFingerprint).encode()
     val qr = remember(text) { BarcodeEncoder().encodeBitmap(text, BarcodeFormat.QR_CODE, 600, 600) }
     Image(qr.asImageBitmap(), "Invitation QR", Modifier.size(220.dp))
     Text("Anyone with this code can ask to join. Nobody gets access without approval.", style = MaterialTheme.typography.bodySmall)
     TextButton({ ctx.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("invitation", text)) }) { Text("Copy invitation") }
     OutlinedButton({ ui.ask("Replace invitation?", "The current QR code will stop working.", "Replace") { ui.io { account.api().post("/invite"); account.refresh() } } }) { Text("Replace invitation") }
    }
    devices.forEach { d ->
     val self = d.getString("id") == account.device
     Card(Modifier.fillMaxWidth().clickable { details = d }) {
      Column(Modifier.padding(12.dp)) {
       Text(d.getString("name") + if (self) " (this phone)" else "", style = MaterialTheme.typography.titleSmall)
       Text(if (d.getString("status") == "pending") "Waiting for approval" else listOfNotNull("${d.optInt("synced")} items in cloud",
        "can view yours".takeIf { !self && d.optInt("canViewMe") == 1 }, "shares with you".takeIf { !self && d.optInt("canView") == 1 }).joinToString(", "))
      }
     }
    }
    if (devices.size < 2) Empty("Only this phone", "Show the invitation QR to another phone.")
    if (invite == null) TextButton({ ui.ask("Leave group?", "Your cloud copies are deleted.", "Leave") { ui.io { account.sharing = false; Sync.cancel(ctx); Sync.awaitIdle(); account.api().call("DELETE", "/devices/${account.device}"); account.reset() } } }) { Text("Leave group") }
   }
  }
 }
 details?.let { d ->
  val id = d.getString("id"); val self = id == account.device
  val owner = account.me.optString("owner") == account.device
  val print = account.fingerprintOf(d)
  fun act(run: () -> Unit) { details = null; ui.io { run(); account.refresh() } }
  AlertDialog(onDismissRequest = { details = null }, title = { Text(d.getString("name")) },
   text = {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
     Text("Key: $print"); if (!self) Text("Compare this with the key shown on that phone before approving.")
     Text("Cloud use: ${bytesText(d.optLong("bytes"))}")
     if (owner && !self && d.getString("status") == "pending") {
      Button({ act { account.api().post("/devices/$id") } }) { Text("Keys match, approve") }
      OutlinedButton({ act { account.api().call("DELETE", "/devices/$id") } }) { Text("Reject") }
     }
     if (!self && d.getString("status") == "active") {
      if (d.optInt("canViewMe") == 1) OutlinedButton({ act { account.api().call("DELETE", "/grants/$id") } }) { Text("Stop this device viewing my gallery") }
      else Button({ act { account.grant(d) } }) { Text("Keys match, let it view my gallery") }
      if (owner) TextButton({ details = null; ui.ask("Remove device?", "It loses access and its cloud copies are deleted.", "Remove") { act { account.api().call("DELETE", "/devices/$id") } } }) { Text("Remove from group") }
     }
    }
   }, confirmButton = { TextButton({ details = null }) { Text("Close") } })
 }
}

@Composable fun SyncTab(ui: Ui) {
 val ctx = LocalContext.current
 val account = ui.account
 ui.tick
 val state = remember(ui.tick, SyncStatus.done, SyncStatus.running) { account.syncSnapshot() }
 Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
  Text("Sync", style = MaterialTheme.typography.headlineMedium)
  if (account.status != "active") { Empty("Not connected", "Join or create a group in Devices."); return@Column }
  if (!account.sharing) {
   Empty("Sharing is off", "Pick albums in Gallery, then start sharing.")
  } else {
   Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
     if (SyncStatus.running) {
      Text(if (SyncStatus.total == 0) "Checking for changes" else "${SyncStatus.done + 1} of ${SyncStatus.total}: ${SyncStatus.file}")
      LinearProgressIndicator(progress = { SyncStatus.percent / 100f }, modifier = Modifier.fillMaxWidth())
      Text("${SyncStatus.percent}%")
     } else Text(if (account.paused) "Paused" else SyncStatus.message.ifEmpty { "Idle. Uploads wait for a suitable network and battery." })
     Text("Last successful sync: ${time(state.lastSuccess)}", style = MaterialTheme.typography.bodySmall)
     Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      if (account.paused) Button({ account.paused = false; Sync.now(ctx); Sync.schedule(ctx); ui.tick++ }) { Text("Resume") }
      else {
       Button({ Sync.now(ctx) }, enabled = !SyncStatus.running) { Text("Sync now") }
       OutlinedButton({ account.paused = true; Sync.cancel(ctx); ui.tick++ }) { Text("Pause") }
      }
      if (SyncStatus.running) TextButton({ Sync.cancel(ctx); Sync.schedule(ctx) }) { Text("Cancel") }
     }
    }
   }
   Row(verticalAlignment = Alignment.CenterVertically) {
    Text("Sync automatically in the background", Modifier.weight(1f))
    Switch(account.auto, { on ->
     val apply = { account.auto = on; Sync.schedule(ctx); ui.tick++ }
     if (on) ui.ask("Turn on automatic sync?", "New files in selected albums will upload in the background, with a notification.", "Turn on") { apply() } else apply()
    })
   }
   Row(verticalAlignment = Alignment.CenterVertically) {
    Text("Wi-Fi only", Modifier.weight(1f))
    Switch(account.wifiOnly, { account.wifiOnly = it; Sync.cancel(ctx); Sync.schedule(ctx); ui.tick++ })
   }
  }
  if (account.sharing || account.hasGalleryKey) OutlinedButton({
   ui.ask("Stop sharing?", "Uploading stops, your cloud copies are deleted and every viewer loses access. Files they already downloaded stay with them.", "Stop sharing") { ui.io { account.stopSharing(); account.refresh() } }
  }) { Text("Stop sharing and delete cloud copies") }
  if (state.failed.length() > 0) {
   Text("Failed uploads", style = MaterialTheme.typography.titleMedium)
   state.failed.keys().asSequence().toList().forEach { k -> state.failed.getJSONObject(k).let { Text("${it.getString("name")}: ${it.getString("error")}") } }
  }
  if (state.history.length() > 0) {
   Text("History", style = MaterialTheme.typography.titleMedium)
   for (i in 0 until state.history.length()) state.history.getJSONObject(i).let { Text("${time(it.getLong("at"))}: ${it.getString("text")}", style = MaterialTheme.typography.bodySmall) }
  }
 }
}
