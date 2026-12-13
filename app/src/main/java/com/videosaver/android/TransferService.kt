package com.videosaver.android

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

class TransferService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val running = mutableMapOf<String, String>()
    private var latestStart = 0

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannels(listOf(
            NotificationChannel(PROGRESS, getString(R.string.active_channel), NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(RESULT, getString(R.string.results_channel), NotificationManager.IMPORTANCE_DEFAULT),
        ))
    }

    override fun onStartCommand(intent: Intent, flags: Int, startId: Int): Int {
        latestStart = startId
        val key = requireNotNull(intent.getStringExtra("key"))
        val selection = prepared.remove(key)
        running[key] = selection?.options?.title ?: getString(R.string.checking_link)
        startForeground(FOREGROUND, progress())
        scope.launch {
            try {
                val downloader = VideoDownload(applicationContext)
                val saved = withContext(Dispatchers.IO) {
                    val selected = selection ?: restore(intent, downloader)
                    downloader.save(selected.options, requireNotNull(selected.choice),
                        update = { percent -> withContext(Dispatchers.Main) { refresh(key, percent) } },
                        saving = { withContext(Dispatchers.Main) { refresh(key, null, true) } })
                }
                ensureActive()
                val open = PlayerActivity.intent(this@TransferService, listOf(saved), 0).apply {
                    action = "com.videosaver.android.PLAY.$key"
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val tap = PendingIntent.getActivity(this@TransferService, 0, open,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                result(key, if (saved.isAudio) R.string.audio_done else R.string.video_done, saved.displayName, tap)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                val reason = when (error) {
                    is DownloadException -> error.code?.let { getString(error.messageId, it) } ?: getString(error.messageId)
                    is java.net.SocketTimeoutException -> getString(R.string.error_timeout)
                    is SecurityException -> getString(R.string.error_gallery)
                    else -> getString(R.string.error_io)
                }
                result(key, R.string.error_title, reason)
            } finally {
                running.remove(key)
                if (running.isEmpty()) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelfResult(latestStart)
                } else refresh(running.keys.first(), null)
            }
        }
        return START_REDELIVER_INTENT
    }

    // A redelivered request loses its in-memory formats. Resolve fresh signed URLs
    // and require the requested quality instead of silently switching resolutions.
    private fun restore(intent: Intent, downloader: VideoDownload): DownloadSelection {
        val url = VideoLink.asUrl(intent.getStringExtra("url").orEmpty()) ?: throw DownloadException(R.string.error_link)
        val options = downloader.inspect(url)
        val audio = intent.getBooleanExtra("audio", false)
        val index = options.videos.indexOfFirst { it.height == intent.getIntExtra("height", 0) }
        val selection = DownloadSelection(options, index, audio)
        if (selection.choice == null) throw DownloadException(R.string.error_missing)
        return selection
    }

    private fun progress(percent: Int? = null, saving: Boolean = false): Notification {
        val text = if (running.size > 1) getString(R.string.active_count, running.size) else running.values.first()
        val title = when {
            running.size > 1 -> getString(R.string.app_name)
            saving -> getString(R.string.saving)
            percent != null -> getString(R.string.progress, percent)
            else -> getString(R.string.downloading)
        }
        return NotificationCompat.Builder(this, PROGRESS)
            .setSmallIcon(R.drawable.ic_download).setColor(getColor(R.color.accent))
            .setContentTitle(title).setContentText(text)
            .setProgress(100, percent ?: 0, percent == null || running.size > 1)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOnlyAlertOnce(true).setOngoing(true).build()
    }

    private fun refresh(key: String, percent: Int?, saving: Boolean = false) {
        if (key in running && running.size == 1) post(null, FOREGROUND, progress(percent, saving))
    }

    private fun result(key: String, title: Int, detail: String, tap: PendingIntent? = null) {
        val alert = NotificationCompat.Builder(this, RESULT)
            .setSmallIcon(R.drawable.ic_download).setColor(getColor(R.color.accent))
            .setContentTitle(getString(title)).setContentText(detail)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
            .setAutoCancel(true).setContentIntent(tap).build()
        post(key, 2, alert)
    }

    private fun post(tag: String?, id: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        notifications.notify(tag, id, notification)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        running.keys.forEach { result(it, R.string.error_title, getString(R.string.transfer_timeout)) }
        running.clear()
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    internal companion object {
        private const val PROGRESS = "transfers"
        private const val RESULT = "results"
        private const val FOREGROUND = 1
        // Only accessed from the main thread. Large stream manifests stay out of Binder.
        private val prepared = mutableMapOf<String, DownloadSelection>()

        fun start(context: Context, url: String, selected: DownloadSelection) {
            val key = UUID.randomUUID().toString()
            val request = Intent(context, TransferService::class.java)
                .putExtra("key", key).putExtra("url", url).putExtra("audio", selected.audioMode)
                .putExtra("height", (selected.choice as? DownloadChoice.Video)?.height ?: 0)
            prepared[key] = selected
            try {
                checkNotNull(context.startForegroundService(request))
            } catch (e: Exception) {
                prepared.remove(key)
                throw IllegalStateException(e)
            }
        }
    }
}
