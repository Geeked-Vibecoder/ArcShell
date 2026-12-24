package dev.arcshell.download

import android.content.Context
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.*
import dev.arcshell.data.LocalStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class DownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo()
    private fun foregroundInfo(): ForegroundInfo {
        val channelId = "arcshell_downloads"
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) manager.createNotificationChannel(NotificationChannel(channelId, "ArcShell downloads", NotificationManager.IMPORTANCE_LOW))
        val notification = NotificationCompat.Builder(applicationContext, channelId)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("ArcShell download")
            .setContentText("Downloading game files")
            .setOngoing(true)
            .setProgress(100, 0, true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ForegroundInfo(4201, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else ForegroundInfo(4201, notification)
    }
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val id = inputData.getString(KEY_ID) ?: return@withContext Result.failure()
        val url = inputData.getString(KEY_URL) ?: return@withContext Result.failure()
        val platform = inputData.getString(KEY_PLATFORM) ?: "Other"
        val expected = inputData.getString(KEY_SHA256).orEmpty().lowercase()
        setForeground(foregroundInfo())
        try {
            val configuredRoot = inputData.getString(KEY_ROOT).orEmpty()
            val romRoot = if (configuredRoot.isBlank()) File(applicationContext.getExternalFilesDir(null), "roms") else File(configuredRoot)
            val folder = File(romRoot, platform.replace(Regex("[^A-Za-z0-9_-]"), "_")).apply { mkdirs() }
            val target = File(folder, inputData.getString(KEY_FILENAME) ?: "$id.bin")
            val offset = if (target.exists()) target.length() else 0L
            val request = Request.Builder().url(url).apply { if (offset > 0) header("Range", "bytes=$offset-") }.build()
            OkHttpClient.Builder().callTimeout(0, TimeUnit.SECONDS).build().newCall(request).execute().use { response ->
                check(response.isSuccessful) { "Download returned HTTP ${response.code}" }
                val append = offset > 0 && response.code == 206
                if (offset > 0 && !append) target.delete()
                val total = response.body?.contentLength()?.let { it + if (append) offset else 0 } ?: -1L
                response.body?.byteStream()?.use { input -> FileOutputStream(target, append).buffered().use { output ->
                    val buffer = ByteArray(128 * 1024); var count: Long = if (append) offset else 0
                    while (true) {
                        if (isStopped) return@withContext Result.failure()
                        val read = input.read(buffer); if (read < 0) break
                        output.write(buffer, 0, read); count += read
                        if (total > 0) setProgress(workDataOf("progress" to (count * 100 / total).toInt(), "bytes" to count))
                    }
                } }
            }
            if (expected.isNotBlank()) {
                val digest = MessageDigest.getInstance("SHA-256")
                target.inputStream().use { stream -> val buf = ByteArray(128 * 1024); while (true) { val n = stream.read(buf); if (n < 0) break; digest.update(buf, 0, n) } }
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                if (actual != expected) { target.delete(); error("SHA-256 verification failed") }
            }
            val db = LocalStore.get(applicationContext)
            db.games().find(id)?.let { db.games().put(it.copy(localPath = target.absolutePath)) }
            Result.success(workDataOf("path" to target.absolutePath))
        } catch (e: Exception) { Result.failure(workDataOf("error" to (e.message ?: "Download failed"))) }
    }
    companion object {
        const val KEY_ID = "id"; const val KEY_URL = "url"; const val KEY_PLATFORM = "platform"; const val KEY_SHA256 = "sha256"; const val KEY_FILENAME = "filename"; const val KEY_ROOT = "root"
        fun enqueue(context: Context, id: String, url: String, platform: String, sha256: String, title: String, root: String = "") {
            val safeName = title.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "$id.bin" }
            val request = OneTimeWorkRequestBuilder<DownloadWorker>().setInputData(workDataOf(KEY_ID to id, KEY_URL to url, KEY_PLATFORM to platform, KEY_SHA256 to sha256, KEY_FILENAME to safeName, KEY_ROOT to root)).setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
            WorkManager.getInstance(context).enqueueUniqueWork("download-$id", ExistingWorkPolicy.KEEP, request)
        }
    }
}






