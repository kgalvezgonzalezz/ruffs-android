package com.ruffs.wear

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.wear.tiles.TileService
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService

/**
 * Las respuestas siempre se guardan aquí (aunque la app esté cerrada). Si la
 * pantalla de RUFFS no está abierta, además se avisa con una notificación.
 */
class AnswerListenerService : WearableListenerService() {

    override fun onMessageReceived(event: MessageEvent) {
        if (event.path != WatchLink.PATH_ANSWER && event.path != WatchLink.PATH_ERROR) return
        val (id, text) = WatchLink.parse(event.data) ?: return
        val err = event.path == WatchLink.PATH_ERROR
        WatchLink.save(this, id, answer = text, error = err)
        TileService.getUpdater(this).requestUpdate(RuffsTileService::class.java)
        if (MainActivity.visible) return
        notify(text, err)
    }

    private fun notify(text: String, err: Boolean) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("ruffs_answers", getString(R.string.channel_answers), NotificationManager.IMPORTANCE_HIGH))
        val open = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(this, "ruffs_answers")
            .setSmallIcon(R.drawable.ic_ruffs_mono)
            .setColor(ContextCompat.getColor(this, R.color.prisma_violet))
            .setContentTitle(getString(if (err) R.string.error_title else R.string.app_name))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        runCatching { nm.notify(4201, n) }
    }
}
