package rga
import android.Manifest.permission.POST_NOTIFICATIONS
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.*

private val Light = lightColorScheme(primary = Color(0xFF2F4B5C), onPrimary = Color.White, secondaryContainer = Color(0xFFDCE5EA),
 background = Color(0xFFF7F7F5), surface = Color(0xFFF7F7F5), surfaceVariant = Color(0xFFE9EAE7))
private val Dark = darkColorScheme(primary = Color(0xFFA9C3D3), onPrimary = Color(0xFF10232F), secondaryContainer = Color(0xFF2D3F4A),
 background = Color(0xFF121416), surface = Color(0xFF121416), surfaceVariant = Color(0xFF23272A))

/** Shared screen state: background calls, errors and re-reading saved data. */
class Ui(val account: Account, private val scope: CoroutineScope) {
 var tick by mutableIntStateOf(0)
 var busy by mutableStateOf(false)
 var error by mutableStateOf("")
 var confirm by mutableStateOf<Confirm?>(null)
 fun io(block: () -> Unit) {
  scope.launch {
   busy = true; error = ""
   try { withContext(Dispatchers.IO) { block() } } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message ?: "Something went wrong" }
   busy = false; tick++
  }
 }
 fun ask(title: String, text: String, action: String, run: () -> Unit) { confirm = Confirm(title, text, action, run) }
}
class Confirm(val title: String, val text: String, val action: String, val onConfirm: () -> Unit)

fun Context.online() = getSystemService(ConnectivityManager::class.java).activeNetwork != null

@Composable fun App() {
 val activity = LocalContext.current as ComponentActivity
 val scope = rememberCoroutineScope()
 val ui = remember { Ui(Account(activity), scope) }
 var tab by remember { mutableIntStateOf(0) }
 var live by remember { mutableStateOf(false) }
 // Permissions, network and membership can all change while the app is in the background.
 DisposableEffect(Unit) {
  val observer = LifecycleEventObserver { _, event ->
   if (event == Lifecycle.Event.ON_RESUME) { ui.tick++; if (ui.account.status.isNotEmpty() && activity.online()) ui.io { ui.account.refresh() } }
  }
  activity.lifecycle.addObserver(observer)
  onDispose { activity.lifecycle.removeObserver(observer) }
 }
 LaunchedEffect(SyncStatus.running) { ui.tick++ }
 MaterialTheme(if (isSystemInDarkTheme()) Dark else Light) {
  Surface(Modifier.fillMaxSize()) {
   if (live) { BackHandler { live = false }; Box(Modifier.safeDrawingPadding()) { Home() } }
   else {
    val tabs = listOf("Gallery" to Icons.Default.Home, "Cloud" to Icons.Default.List, "Devices" to Icons.Default.Phone, "Sync" to Icons.Default.Refresh, "Settings" to Icons.Default.Settings)
    val wide = LocalConfiguration.current.screenWidthDp >= 600
    Scaffold(bottomBar = {
     if (!wide) NavigationBar { tabs.forEachIndexed { i, (name, icon) -> NavigationBarItem(tab == i, { tab = i }, { Icon(icon, null) }, label = { Text(name) }) } }
    }) { padding ->
     Row(Modifier.fillMaxSize().padding(padding)) {
      if (wide) NavigationRail { tabs.forEachIndexed { i, (name, icon) -> NavigationRailItem(tab == i, { tab = i }, { Icon(icon, null) }, label = { Text(name) }) } }
      Column(Modifier.fillMaxSize()) {
       if (ui.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
       if (!activity.online()) Banner("Offline. Showing what is saved on this phone.")
       if (ui.error.isNotEmpty()) Banner(ui.error, true) { ui.error = "" }
       Crossfade(tab, label = "tab") { t ->
        when (t) { 0 -> GalleryTab(ui); 1 -> CloudTab(ui); 2 -> DevicesTab(ui); 3 -> SyncTab(ui); else -> SettingsTab(ui) { live = true } }
       }
      }
     }
    }
   }
   ui.confirm?.let { c ->
    AlertDialog(onDismissRequest = { ui.confirm = null }, title = { Text(c.title) }, text = { Text(c.text) },
     confirmButton = { TextButton({ ui.confirm = null; c.onConfirm() }) { Text(c.action) } },
     dismissButton = { TextButton({ ui.confirm = null }) { Text("Cancel") } })
   }
  }
 }
}

@Composable fun Banner(text: String, error: Boolean = false, dismiss: (() -> Unit)? = null) {
 Surface(color = if (error) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
  Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
   Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
   if (dismiss != null) TextButton(dismiss) { Text("Dismiss") }
  }
 }
}
@Composable fun Empty(title: String, detail: String, action: String? = null, run: () -> Unit = {}) {
 Column(Modifier.fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
  Text(title, style = MaterialTheme.typography.titleMedium)
  Text(detail, style = MaterialTheme.typography.bodyMedium)
  if (action != null) Button(run) { Text(action) }
 }
}
@Composable fun Skeleton(modifier: Modifier) {
 val alpha by rememberInfiniteTransition(label = "skeleton").animateFloat(0.4f, 1f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "alpha")
 Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = alpha)))
}
fun bytesText(bytes: Long) = if (bytes >= 1_000_000_000) "%.1f GB".format(bytes / 1e9) else "%.1f MB".format(bytes / 1e6)

@Composable fun SettingsTab(ui: Ui, live: () -> Unit) {
 val ctx = LocalContext.current
 val account = ui.account
 val notify = rememberLauncherForActivityResult(RequestPermission()) { ui.tick++ }
 val media = rememberLauncherForActivityResult(RequestMultiplePermissions()) { ui.tick++ }
 ui.tick
 val cache = remember(ui.tick) { listOf("thumbs", "view").sumOf { d -> java.io.File(ctx.cacheDir, d).walk().filter { it.isFile }.sumOf { it.length() } } }
 Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
  Text("Settings", style = MaterialTheme.typography.headlineMedium)
  Text("Media access: " + when (ctx.mediaAccess()) { Access.FULL -> "all photos and videos"; Access.PARTIAL -> "selected items only"; Access.NONE -> "not allowed" })
  OutlinedButton({ media.launch(mediaPermissions()) }) { Text("Change media access") }
  if (Build.VERSION.SDK_INT >= 33) OutlinedButton({ notify.launch(POST_NOTIFICATIONS) }) { Text("Allow sync notifications") }
  OutlinedButton({ ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))) }) { Text("App permissions in Android") }
  HorizontalDivider()
  Text("Cached previews: ${bytesText(cache)}")
  OutlinedButton({ ui.io { java.io.File(ctx.cacheDir, "thumbs").deleteRecursively(); java.io.File(ctx.cacheDir, "view").deleteRecursively() } }) { Text("Clear cache") }
  Text("Downloads stay until you remove them. Downloads and previews are stored unencrypted in the app's private storage.", style = MaterialTheme.typography.bodySmall)
  HorizontalDivider()
  if (account.status.isNotEmpty()) {
   Text("Server: ${account.server}")
   Text("This phone's key: ${account.fingerprint}")
   Text("There is no key recovery. Uninstalling loses access to this phone's cloud copies.", style = MaterialTheme.typography.bodySmall)
  }
  HorizontalDivider()
  TextButton(live) { Text("Live phone-to-phone connection") }
 }
}
