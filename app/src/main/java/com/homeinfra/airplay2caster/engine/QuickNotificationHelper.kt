package com.homeinfra.airplay2caster.engine

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.homeinfra.airplay2caster.R
import com.homeinfra.airplay2caster.ui.QuickPickerActivity

/**
 * Posts or cancels a passive, zero-background-process quick-access notification
 * so the user can open the speaker/group picker directly from the notification shade
 * even while Lithe Open is completely closed.
 */
object QuickNotificationHelper {
    private const val CHANNEL_ID = "lithe_quick_access_v2"
    private const val NOTIFICATION_ID = 2002

    fun canPostNotifications(context: Context): Boolean {
        val appContext = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return NotificationManagerCompat.from(appContext).areNotificationsEnabled()
    }

    fun sync(context: Context, enabled: Boolean): Boolean {
        val appContext = context.applicationContext
        val nm = appContext.getSystemService(NotificationManager::class.java) ?: return false
        if (!enabled) {
            nm.cancel(NOTIFICATION_ID)
            return true
        }
        if (!canPostNotifications(appContext)) {
            return false
        }
        ensureChannel(nm)

        val pickerIntent = PendingIntent.getActivity(
            appContext,
            201,
            Intent(appContext, QuickPickerActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_speaker_cast)
            .setContentTitle(appContext.getString(R.string.app_name))
            .setContentText("Tap to pick speakers or cast a group")
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
            .setContentIntent(pickerIntent)
            .addAction(0, "Pick Speakers", pickerIntent)
            .build()

        return runCatching {
            nm.notify(NOTIFICATION_ID, notification)
            true
        }.getOrDefault(false)
    }

    private fun ensureChannel(nm: NotificationManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Quick Speaker Access",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Pinned shortcut in the notification shade to pick speakers"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            nm.createNotificationChannel(channel)
        }
    }
}
