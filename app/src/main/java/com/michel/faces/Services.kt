package com.michel.faces

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.widget.ImageView
import java.util.concurrent.Executors

/** Scans the whole gallery in the background, even if the app is closed. */
class ScanService : Service() {

    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notif(): Notification {
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ScanService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        val open = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val t = Engine.total.toInt().coerceAtLeast(0)
        val d = Engine.done.toInt().coerceIn(0, t.coerceAtLeast(0))
        return Notification.Builder(this, App.CH_SCAN)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("وجوه: عم فتّش بالصور")
            .setContentText(if (t > 0) "$d من $t" else Engine.phase)
            .setProgress(t, d, t == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null as android.graphics.drawable.Icon?, "وقّف", stop).build())
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Engine.init(this)
        if (intent?.action == ACTION_STOP) {
            Engine.cancel = true
            if (!started) stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIF_ID, notif(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (!started) {
            started = true
            val nm = getSystemService(NotificationManager::class.java)
            Engine.scanExec.execute {
                try {
                    Engine.scanAll { main.post { if (started) nm.notify(NOTIF_ID, notif()) } }
                } catch (t: Throwable) {
                    Engine.lastError = t.message
                } finally {
                    main.post {
                        started = false
                        stopForeground(Service.STOP_FOREGROUND_REMOVE)
                        stopSelf()
                        Engine.changed()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    companion object {
        const val ACTION_STOP = "stop"
        const val NOTIF_ID = 7
        @Volatile var started = false

        fun start(c: Context) = c.startForegroundService(Intent(c, ScanService::class.java))
        fun stop(c: Context) {
            Engine.cancel = true
            c.startService(Intent(c, ScanService::class.java).setAction(ACTION_STOP))
        }
    }
}

/** Wakes up when new photos/videos land on the phone. */
class NewMediaJob : JobService() {

    override fun onStartJob(params: JobParameters): Boolean {
        Engine.init(this)
        if (!Prefs.initialDone(this) || !Prefs.auto(this) || ScanService.started || Engine.running) {
            Handler(Looper.getMainLooper()).post { schedule(applicationContext) }
            return false
        }
        Engine.scanExec.execute {
            try {
                Engine.incremental()
            } catch (_: Throwable) {
            } finally {
                jobFinished(params, false)
                Handler(Looper.getMainLooper()).post { schedule(applicationContext) }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        Engine.cancel = true
        return false
    }

    companion object {
        private const val JOB_ID = 77

        fun schedule(c: Context) {
            val js = c.getSystemService(JobScheduler::class.java) ?: return
            if (js.getPendingJob(JOB_ID) != null) return
            val info = JobInfo.Builder(JOB_ID, ComponentName(c, NewMediaJob::class.java))
                .addTriggerContentUri(
                    JobInfo.TriggerContentUri(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS
                    )
                )
                .addTriggerContentUri(
                    JobInfo.TriggerContentUri(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS
                    )
                )
                .setTriggerContentUpdateDelay(15_000)
                .setTriggerContentMaxDelay(120_000)
                .build()
            try {
                js.schedule(info)
            } catch (_: Throwable) {
            }
        }
    }
}

/** Loads small previews for the grids. */
class ThumbLoader(private val c: Context) {
    private val cache = object : LruCache<String, Bitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val pool = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())

    fun load(uri: String, iv: ImageView) {
        iv.tag = uri
        val hit = cache.get(uri)
        if (hit != null) {
            iv.setImageBitmap(hit)
            return
        }
        iv.setImageDrawable(null)
        pool.execute {
            if (iv.tag != uri) return@execute
            val b = try {
                c.contentResolver.loadThumbnail(Uri.parse(uri), Size(320, 320), null)
            } catch (t: Throwable) {
                null
            }
            if (b != null) cache.put(uri, b)
            main.post { if (iv.tag == uri) iv.setImageBitmap(b) }
        }
    }
}
