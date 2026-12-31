package rga
import android.Manifest.permission.*
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.os.Build
import android.provider.MediaStore
import android.util.Size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.work.*
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

fun Context.mediaAccess(): Access {
 fun has(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
 return mediaAccess(Build.VERSION.SDK_INT, has(READ_MEDIA_IMAGES), has(READ_MEDIA_VIDEO), has(READ_MEDIA_VISUAL_USER_SELECTED), has(READ_EXTERNAL_STORAGE))
}
fun mediaPermissions() = when {
 Build.VERSION.SDK_INT >= 34 -> arrayOf(READ_MEDIA_IMAGES, READ_MEDIA_VIDEO, READ_MEDIA_VISUAL_USER_SELECTED)
 Build.VERSION.SDK_INT >= 33 -> arrayOf(READ_MEDIA_IMAGES, READ_MEDIA_VIDEO)
 else -> arrayOf(READ_EXTERNAL_STORAGE)
}

/** Media the user has let the app see, newest first. */
fun Context.deviceMedia(): List<LocalItem> {
 val out = mutableListOf<LocalItem>()
 contentResolver.query(MediaStore.Files.getContentUri("external"),
  arrayOf("_id", "_display_name", "_size", "date_modified", "media_type", "bucket_display_name"), "media_type IN (1,3)", null, "date_added DESC")?.use { c ->
  while (c.moveToNext()) out += LocalItem(c.getLong(0), c.getInt(4) == 3, c.getString(1) ?: "file", c.getString(5) ?: "Other", c.getLong(2), c.getLong(3))
 }
 return out
}

class AndroidPhone(private val ctx: Context) : Phone {
 // A failed query must not look like an empty library.
 override fun items() = if (ctx.mediaAccess() == Access.NONE) null else ctx.deviceMedia()
 override fun original(item: LocalItem, into: File) {
  ctx.contentResolver.openInputStream(mediaUri(item.id, item.video))!!.use { i -> into.outputStream().use { i.copyTo(it) } }
 }
 override fun thumbnail(item: LocalItem, into: File) {
  val b = ctx.contentResolver.loadThumbnail(mediaUri(item.id, item.video), Size(384, 384), null)
  into.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 80, it) }
 }
}

/** What the running worker is doing, observed by the UI. */
object SyncStatus {
 var running by mutableStateOf(false)
 var file by mutableStateOf("")
 var done by mutableStateOf(0)
 var total by mutableStateOf(0)
 var percent by mutableStateOf(0)
 var message by mutableStateOf("")
}

object Sync {
 private const val NOW = "sync-now"
 private const val AUTO = "sync-auto"
 val busy = AtomicBoolean(false)

 private fun constraints(a: Account) = Constraints.Builder()
  .setRequiredNetworkType(if (a.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
  .setRequiresBatteryNotLow(true).setRequiresStorageNotLow(true).build()

 fun now(ctx: Context) {
  val a = Account(ctx)
  if (!a.sharing || a.paused) return
  WorkManager.getInstance(ctx).enqueueUniqueWork(NOW, ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<SyncWorker>()
   .setConstraints(constraints(a)).setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build())
 }
 /** Applies the automatic-sync settings. Periodic work runs at most every 15 minutes, when Android allows. */
 fun schedule(ctx: Context) {
  val a = Account(ctx); val work = WorkManager.getInstance(ctx)
  if (a.sharing && a.auto && !a.paused) work.enqueueUniquePeriodicWork(AUTO, ExistingPeriodicWorkPolicy.UPDATE,
   PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES).setConstraints(constraints(a)).build())
  else work.cancelUniqueWork(AUTO)
 }
 fun cancel(ctx: Context) { WorkManager.getInstance(ctx).cancelUniqueWork(NOW); WorkManager.getInstance(ctx).cancelUniqueWork(AUTO) }
 /** Call off the main thread. */
 fun awaitIdle() {
  var tries = 0
  while (busy.get()) { check(++tries < 600) { "Sync is still stopping. Try again." }; Thread.sleep(100) }
 }
}

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
 private val manager get() = applicationContext.getSystemService(NotificationManager::class.java)
 private fun notification(text: String, percent: Int): Notification {
  manager.createNotificationChannel(NotificationChannel("sync", "Cloud sync", NotificationManager.IMPORTANCE_LOW))
  return Notification.Builder(applicationContext, "sync").setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle("Uploading shared media")
   .setContentText(text).setProgress(100, percent, false).setOngoing(true).setOnlyAlertOnce(true)
   .addAction(Notification.Action.Builder(null, "Cancel", WorkManager.getInstance(applicationContext).createCancelPendingIntent(id)).build()).build()
 }

 override suspend fun doWork(): Result {
  val account = Account(applicationContext)
  if (!account.sharing || account.paused || account.status != "active") return Result.success()
  if (!Sync.busy.compareAndSet(false, true)) return Result.success()
  try {
   // Android may refuse a foreground service from the background; the upload then runs as ordinary work.
   runCatching { setForeground(ForegroundInfo(7, notification("Preparing", 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)) }
   return withContext(Dispatchers.IO) { upload(account) }
  } finally { Sync.busy.set(false); SyncStatus.running = false }
 }

 private fun upload(account: Account): Result {
  SyncStatus.running = true; SyncStatus.message = ""; SyncStatus.file = ""; SyncStatus.total = 0
  var shown = -1
  val engine = SyncEngine(account.api(), account.galleryKey(), account.epoch, AndroidPhone(applicationContext), account.syncState(),
   File(applicationContext.cacheDir, "sync"), { !isStopped && account.sharing && !account.paused && applicationContext.mediaAccess() != Access.NONE },
   progress = { name, done, total, percent ->
    SyncStatus.file = name; SyncStatus.done = done; SyncStatus.total = total; SyncStatus.percent = percent
    val step = done * 1000 + percent / 5
    if (step != shown) { shown = step; runCatching { manager.notify(7, notification("${done + 1}/$total $name", percent)) } }
   })
  val outcome = runCatching { engine.run(account.selection) }.getOrElse { Outcome.RETRY }
  SyncStatus.message = when (outcome) {
   Outcome.DONE -> "Up to date"
   Outcome.STOPPED -> "Stopped"
   Outcome.NO_PERMISSION -> "Media permission was removed"
   Outcome.REVOKED -> "The server refused this phone"
   Outcome.QUOTA -> "Cloud storage is full"
   Outcome.RETRY -> "Interrupted. It will retry."
  }
  return if (outcome == Outcome.RETRY && runAttemptCount < 5) Result.retry() else Result.success()
 }
}
