package com.ruffs.wear

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService

/**
 * Las respuestas siempre se guardan aquí (aunque la app esté cerrada). Si la
 * pantalla de RUFFS no está abierta, además se avisa con una notificación; al
 * abrirla, RUFFS la lee en voz alta.
 */
class AnswerListenerService : WearableListenerService() {

    override fun onMessageReceived(event: MessageEvent) = handle(applicationContext, event.path, event.data)

    companion object {
        fun handle(ctx: Context, path: String, data: ByteArray) {
            if (path != WatchLink.PATH_ANSWER && path != WatchLink.PATH_ERROR) return
            try {
                val (id, text) = WatchLink.parse(data) ?: return
                val err = path == WatchLink.PATH_ERROR
                WatchLink.save(ctx, id, answer = text, error = err)
                RuffsTileService.refresh(ctx)
                if (!MainActivity.visible) notify(ctx, text, err)
            } catch (e: Exception) {
                Log.e("RUFFS-wear", "respuesta en segundo plano", e)
            }
        }

        private fun notify(ctx: Context, text: String, err: Boolean) {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel("ruffs_answers", ctx.getString(R.string.channel_answers), NotificationManager.IMPORTANCE_HIGH))
            val open = PendingIntent.getActivity(
                ctx, 1, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val n = NotificationCompat.Builder(ctx, "ruffs_answers")
                .setSmallIcon(R.drawable.ic_ruffs_mono)
                .setColor(ContextCompat.getColor(ctx, R.color.prisma_violet))
                .setContentTitle(ctx.getString(if (err) R.string.error_title else R.string.app_name))
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(open)
                .build()
            runCatching { nm.notify(4201, n) }
        }
    }
}
