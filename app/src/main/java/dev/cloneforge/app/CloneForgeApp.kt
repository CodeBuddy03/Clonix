package dev.cloneforge.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager

/**
 * Thin Application class: makes sure the notification channels used by
 * [CloneService] and [InstallStatusReceiver] exist.
 */
class CloneForgeApp : Application() {

    override fun onCreate() {
        super.onCreate()
        // Keep the CloniX glass palette stable instead of taking colors from the wallpaper.
        ensureChannels(this)
    }

    private fun createNotificationChannels() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_CLONE_JOBS) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_CLONE_JOBS,
                    getString(R.string.notif_channel_clone_jobs),
                    NotificationManager.IMPORTANCE_LOW
                ).apply { description = getString(R.string.notif_channel_clone_jobs_desc) }
            )
        }
        if (nm.getNotificationChannel(CHANNEL_INSTALL_JOBS) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_INSTALL_JOBS,
                    getString(R.string.notif_channel_install_jobs),
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply { description = getString(R.string.notif_channel_install_jobs_desc) }
            )
        }
    }

    companion object {
        const val CHANNEL_CLONE_JOBS = "clone_jobs"
        const val CHANNEL_INSTALL_JOBS = "install_jobs"

        /** Safe to call from any component; idempotent. */
        fun ensureChannels(context: android.content.Context) {
            (context.applicationContext as? CloneForgeApp)?.createNotificationChannels()
        }
    }
}
