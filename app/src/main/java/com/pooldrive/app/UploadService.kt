package com.pooldrive.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.OpenableColumns
import kotlinx.coroutines.*
import java.io.File
import java.util.Locale

/** What the screen shows about uploads. Only touched on the main thread. */
object UploadState {
    var active = false
    var text = ""
    var percent = 0
    var finished = 0
    var errors = ""
    var listener: (() -> Unit)? = null
    fun changed() { listener?.invoke() }
}

/** Uploads queued files one by one, picking the account with the most free space. */
class UploadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val queue = ArrayDeque<Triple<Uri, String, String?>>()
    private val main = Handler(Looper.getMainLooper())
    private var worker: Job? = null
    private var lastStart = 0
    private val manager by lazy { getSystemService(NotificationManager::class.java) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        manager.createNotificationChannel(NotificationChannel("uploads", "Uploads", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        val first = notification("Preparing upload…", 0, true)
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, first, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(1, first)

        val folder = intent?.getStringExtra("folder").orEmpty()
        val clip = intent?.clipData
        val names = intent?.getStringArrayExtra("names")
        if (clip != null) for (i in 0 until clip.itemCount) queue.addLast(Triple(clip.getItemAt(i).uri, folder, names?.getOrNull(i)))

        if (worker?.isActive != true) worker = scope.launch { work() }
        return START_NOT_STICKY
    }

    private suspend fun work() {
        UploadState.active = true
        UploadState.errors = ""
        var failed = 0
        while (queue.isNotEmpty()) {
            val (uri, folder, newName) = queue.removeFirst()
            try {
                one(uri, folder, newName)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed++
                UploadState.errors += (e.message ?: e.toString()) + "\n"
            }
            UploadState.finished++
            UploadState.changed()
        }
        UploadState.active = false
        UploadState.changed()
        stopForeground(STOP_FOREGROUND_REMOVE)
        manager.notify(2, notification(if (failed == 0) "Upload finished" else "$failed upload(s) failed", 0, false))
        stopSelf(lastStart)
    }

    private suspend fun one(uri: Uri, folder: String, newName: String?) {
        var name = "file"
        var temp: File? = null
        try {
            var size = -1L
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val s = c.getColumnIndex(OpenableColumns.SIZE)
                    if (n >= 0) name = c.getString(n) ?: name
                    if (s >= 0 && !c.isNull(s)) size = c.getLong(s)
                }
            }
            if (newName != null) name = newName
            progress("Preparing $name", 0)
            if (size < 0) {
                // Some apps hide the size, so copy the file first to measure it.
                val copy = File.createTempFile("upload", null, cacheDir)
                temp = copy
                withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)!!.use { src -> copy.outputStream().use { src.copyTo(it) } }
                }
                size = copy.length()
            }

            var best: Pool? = null
            var bestFree = -1L
            for (pool in Store.pools(this)) {
                try {
                    val free = Cloud.quota(this, pool).free
                    if (free >= size && free > bestFree) { best = pool; bestFree = free }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Skip an account that can't be reached and try the others.
                }
            }
            val pool = best ?: error(String.format(Locale.US, "No account has room (%.1f MB).", size / 1048576.0))

            val label = "Uploading $name" + if (queue.isEmpty()) "" else " (+${queue.size} waiting)"
            progress(label, 0)
            val mime = contentResolver.getType(uri) ?: "application/octet-stream"
            val copy = temp
            val id = Cloud.upload(this, pool, name, mime, size, { copy?.inputStream() ?: contentResolver.openInputStream(uri)!! }) {
                percent -> main.post { if (UploadState.active) progress(label, percent) }
            }
            if (folder.isNotEmpty()) Store.change(this) { it.getJSONObject("where").put("${pool.provider}|${pool.email}|$id", folder) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IllegalStateException("$name: ${e.message}", e)
        } finally {
            temp?.delete()
        }
    }

    private fun progress(text: String, percent: Int) {
        UploadState.text = text
        UploadState.percent = percent
        UploadState.changed()
        manager.notify(1, notification(text, percent, true))
    }

    private fun notification(text: String, percent: Int, ongoing: Boolean): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val builder = Notification.Builder(this, "uploads")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("PoolDrive")
            .setContentText(text)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
        if (ongoing) builder.setProgress(100, percent, false)
        return builder.build()
    }

    override fun onDestroy() {
        scope.cancel()
        UploadState.active = false
        super.onDestroy()
    }
}
