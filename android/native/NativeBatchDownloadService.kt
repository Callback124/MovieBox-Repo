package com.moviefox.moviefox

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import com.antonkarpenko.ffmpegkit.FFmpegKit
import com.antonkarpenko.ffmpegkit.ReturnCode
import java.io.File
import java.util.concurrent.Executors

class NativeBatchDownloadService : Service() {
    companion object {
        const val ACTION_PREPARE = "com.moviefox.download.PREPARE_BATCH"
        const val ACTION_START = "com.moviefox.download.START_BATCH"
        const val ACTION_CANCEL = "com.moviefox.download.CANCEL_BATCH"
        const val ACTION_FINISH = "com.moviefox.download.FINISH_BATCH"
        const val EXTRA_TASK_ID = "taskId"
        const val EXTRA_PAYLOAD = "payload"
        const val EXTRA_TOTAL = "total"
        const val PREFS = "moviefox_background_downloads"
        const val CHANNEL_ID = "moviefox_native_batch_downloads"
        const val NOTIFICATION_ID = 8621
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val notificationManager by lazy { getSystemService(NotificationManager::class.java) }
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var activeOutput: File? = null
    @Volatile private var activeTitle = "MovieFox download"
    @Volatile private var currentEpisode = 0
    @Volatile private var episodeCount = 0
    @Volatile private var activePhase = "Starting download"
    @Volatile private var activeCompleted = 0
    @Volatile private var cancelRequested = false
    @Volatile private var batchRunning = false
    private val handler = Handler(Looper.getMainLooper())
    private val progressTicker = object : Runnable {
        override fun run() {
            val output = activeOutput
            if (output != null) {
                val bytes = if (output.exists()) output.length() else 0L
                val pct = if (episodeCount > 0) activeCompleted * 100 / episodeCount else 0
                val detail = if (bytes > 0) "$activePhase · ${bytes / (1024 * 1024)} MB downloaded" else activePhase
                notificationManager.notify(NOTIFICATION_ID, notification(activeTitle, detail, pct, true))
                handler.postDelayed(this, 1000)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) {
            notificationManager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "MovieFox downloads", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun notification(title: String, detail: String, progress: Int, ongoing: Boolean): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID)
            else Notification.Builder(this)
        return builder
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(detail)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setProgress(100, progress.coerceIn(0, 100), false)
            .build()
    }

    private fun saveState(taskId: Long, title: String, status: String, downloaded: Long,
                          total: Long, phase: String, localUri: String? = null,
                          fileName: String = "", reason: Int = 0) {
        val row = JSONObject().apply {
            put("id", taskId)
            put("title", title)
            put("fileName", fileName)
            put("url", "")
            put("status", status)
            put("downloaded", downloaded.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            put("total", total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            put("phase", phase)
            put("reason", reason)
            put("isMusic", false)
            if (localUri != null) put("localUri", localUri)
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("task_$taskId", row.toString()).apply()
    }

    private fun updateProgress(taskId: Long, title: String, completed: Int, total: Int,
                               phase: String, output: File?) {
        val bytes = output?.takeIf { it.exists() }?.length() ?: 0L
        activePhase = phase
        activeCompleted = completed
        saveState(taskId, title, "running", completed.toLong(), total.toLong(),
            if (bytes > 0) "$phase · ${bytes / (1024 * 1024)} MB downloaded" else phase)
        val pct = if (total > 0) completed * 100 / total else 0
        notificationManager.notify(NOTIFICATION_ID,
            notification(title, if (bytes > 0) "$phase · ${bytes / (1024 * 1024)} MB downloaded" else phase, pct, true))
        handler.removeCallbacks(progressTicker)
        handler.postDelayed(progressTicker, 1000)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val taskId = intent?.getLongExtra(EXTRA_TASK_ID, 0L) ?: 0L
        activeTitle = intent?.getStringExtra("title") ?: activeTitle
        startForeground(NOTIFICATION_ID, notification(activeTitle, "Preparing background download", 0, true))
        if (intent?.action == ACTION_CANCEL) {
            cancelRequested = true
            FFmpegKit.cancel()
            if (!batchRunning) {
                saveState(taskId, activeTitle, "cancelled", currentEpisode.toLong(), episodeCount.toLong(), "Cancelled", reason = 2)
                wakeLock?.let { if (it.isHeld) it.release() }
                wakeLock = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_FINISH) {
            wakeLock?.let { if (it.isHeld) it.release() }
            wakeLock = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_PREPARE) {
            episodeCount = intent.getIntExtra(EXTRA_TOTAL, 0)
            acquireDownloadWakeLock()
            saveState(taskId, activeTitle, "running", 0, episodeCount.toLong(), "Preparing stream links · keep app open")
            return START_STICKY
        }
        val payload = intent?.getStringExtra(EXTRA_PAYLOAD)
        if (payload.isNullOrBlank()) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            handler.removeCallbacks(progressTicker)
            handler.post(progressTicker)
            acquireDownloadWakeLock()
        } catch (e: Exception) {
            saveState(taskId, "MovieFox download", "failed", 0, 0, "Could not start foreground download: ${e.message}", reason = 1)
            stopSelf()
            return START_NOT_STICKY
        }
        cancelRequested = false
        batchRunning = true
        executor.execute {
            runBatch(taskId, payload)
        }
        return START_REDELIVER_INTENT
    }

    private fun acquireDownloadWakeLock() {
        if (wakeLock?.isHeld == true) return
        val power = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MovieFox:BatchDownload").apply {
            setReferenceCounted(false)
            acquire(6 * 60 * 60 * 1000L)
        }
    }

    private fun runBatch(taskId: Long, payload: String) {
        val root = JSONObject(payload)
        activeTitle = root.optString("title", "MovieFox download")
        val commands = root.getJSONArray("commands")
        episodeCount = commands.length()
        val previous = getSharedPreferences(PREFS, MODE_PRIVATE).getString("task_$taskId", null)
            ?.let { try { JSONObject(it).optInt("downloaded", 0) } catch (_: Exception) { 0 } } ?: 0
        var completed = previous.coerceIn(0, episodeCount)
        try {
            saveState(taskId, activeTitle, "running", completed.toLong(), episodeCount.toLong(), "Preparing downloads")
            val concatPath = root.getString("concatPath")
            val outputPath = root.getString("outputPath")
            val fileName = root.getString("fileName")
            val gallery = root.optBoolean("gallery", false)
            for (i in 0 until commands.length()) {
                val item = commands.getJSONObject(i)
                val argsJson = item.getJSONArray("args")
                val args = Array(argsJson.length()) { index -> argsJson.getString(index) }
                val output = File(item.getString("outputPath"))
                activeOutput = output
                currentEpisode = i
                if (i < completed && output.exists() && output.length() > 0L) {
                    updateProgress(taskId, activeTitle, completed, episodeCount, "Resuming · episode ${i + 1}/$episodeCount", output)
                    continue
                }
                // A file belonging to the currently interrupted episode is partial;
                // discard it and restart only that episode after service recreation.
                if (output.exists()) output.delete()
                updateProgress(taskId, activeTitle, completed, episodeCount, "Downloading episode ${i + 1}/$episodeCount", output)
                val session = FFmpegKit.executeWithArguments(args)
                if (!ReturnCode.isSuccess(session.returnCode)) {
                    // FFmpegKit's output may contain only the short console output.
                    // Include the complete session log so the actual network/playlist/
                    // muxer failure is visible in the app's download error.
                    val fullLog = try {
                        session.getAllLogsAsString(5000)
                    } catch (_: Exception) {
                        null
                    }
                    val outputLog = try {
                        session.output
                    } catch (_: Exception) {
                        null
                    }
                    val diagnostic = (fullLog?.takeIf { it.isNotBlank() }
                        ?: outputLog?.takeIf { it.isNotBlank() }
                        ?: "No FFmpeg diagnostic log was returned")
                    val tail = diagnostic.takeLast(6000)
                    throw IllegalStateException(
                        "Episode ${i + 1} failed (return code: ${session.returnCode}): ${tail}"
                    )
                }
                if (!output.exists() || output.length() == 0L) {
                    throw IllegalStateException("Episode ${i + 1} produced an empty file")
                }
                completed = i + 1
                updateProgress(taskId, activeTitle, completed, episodeCount, "Downloaded $completed/$episodeCount episodes", output)
            }

            val mergedFile = File(outputPath)
            if (mergedFile.exists()) mergedFile.delete()
            activeOutput = mergedFile
            activePhase = "Merging episodes"
            val mergeArgs = arrayOf("-y", "-f", "concat", "-safe", "0", "-i", concatPath,
                "-c", "copy", "-movflags", "+faststart", outputPath)
            val merge = FFmpegKit.executeWithArguments(mergeArgs)
            if (!ReturnCode.isSuccess(merge.returnCode)) {
                throw IllegalStateException("Could not merge episodes: ${merge.output ?: "FFmpeg error"}")
            }
            val output = File(outputPath)
            if (!output.exists() || output.length() == 0L) throw IllegalStateException("Merged output is empty")
            if (gallery) saveToGallery(output, fileName)
            val bytes = output.length()
            saveState(taskId, activeTitle, "complete", bytes, bytes, "Completed", output.toURI().toString(), fileName)
            notificationManager.notify(NOTIFICATION_ID,
                notification(activeTitle, "Completed · ${bytes / (1024 * 1024)} MB", 100, false))
        } catch (e: Exception) {
            val cancelled = cancelRequested || e.message?.contains("cancel", true) == true
            saveState(taskId, activeTitle, if (cancelled) "cancelled" else "failed",
                completed.toLong(), episodeCount.toLong(), e.message ?: "Download failed", reason = if (cancelled) 2 else 1)
            notificationManager.notify(NOTIFICATION_ID,
                notification(activeTitle, if (cancelled) "Download cancelled" else "Failed: ${e.message}", 0, false))
        } finally {
            activeOutput = null
            batchRunning = false
            handler.removeCallbacks(progressTicker)
            wakeLock?.let { if (it.isHeld) it.release() }
            wakeLock = null
            stopForeground(STOP_FOREGROUND_DETACH)
            stopSelf()
        }
    }

    private fun saveToGallery(source: File, name: String) {
        if (Build.VERSION.SDK_INT < 29) return
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_MOVIES + "/MovieFox")
        }
        val uri = contentResolver.insert(android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Could not create gallery file")
        contentResolver.openOutputStream(uri)?.use { out -> source.inputStream().use { it.copyTo(out) } }
            ?: throw IllegalStateException("Could not write gallery file")
    }

    override fun onDestroy() {
        handler.removeCallbacks(progressTicker)
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        executor.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
