package com.michel.faces

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_SCAN, "الفحص", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_NEWS, "صور جديدة", NotificationManager.IMPORTANCE_DEFAULT)
        )
        Engine.init(this)
    }

    companion object {
        const val CH_SCAN = "scan"
        const val CH_NEWS = "news"
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            NewMediaJob.schedule(context)
        }
    }
}

object Prefs {
    private fun sp(c: Context) = c.getSharedPreferences("faces", Context.MODE_PRIVATE)

    fun videos(c: Context) = sp(c).getBoolean("videos", true)
    fun setVideos(c: Context, v: Boolean) = sp(c).edit().putBoolean("videos", v).apply()

    fun auto(c: Context) = sp(c).getBoolean("auto", true)
    fun setAuto(c: Context, v: Boolean) = sp(c).edit().putBoolean("auto", v).apply()

    fun initialDone(c: Context) = sp(c).getBoolean("initial_done", false)
    fun setInitialDone(c: Context, v: Boolean) = sp(c).edit().putBoolean("initial_done", v).apply()

    fun excludedInit(c: Context) = sp(c).getBoolean("excl_init", false)

    fun excluded(c: Context): Set<String> =
        HashSet(sp(c).getStringSet("excluded", emptySet()) ?: emptySet())

    fun setExcluded(c: Context, s: Set<String>) =
        sp(c).edit().putStringSet("excluded", HashSet(s)).putBoolean("excl_init", true).apply()

    /** Folders that are skipped by default the first time (screenshots, stickers…). */
    fun isJunkBucket(name: String): Boolean {
        val n = name.lowercase()
        return n.contains("screenshot") || n.contains("sticker") || n.contains("screen record") ||
            n.contains("screenrecord") || n.contains("لقطات الشاشة")
    }
}
