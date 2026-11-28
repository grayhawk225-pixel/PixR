package com.pixr.app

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
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Notification de fin de développement (silencieuse si la permission n'a pas été accordée). */
object DevelopNotifier {
    private const val CHANNEL = "pixr_develop"

    fun notifyDone(context: Context, done: Int, failed: Int) {
        if (done + failed == 0) return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val nm = NotificationManagerCompat.from(context)
        if (!nm.areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= 26) {
            val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            mgr.createNotificationChannel(NotificationChannel(CHANNEL, "Développement des photos", NotificationManager.IMPORTANCE_DEFAULT))
        }
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = if (failed == 0) {
            if (done == 1) "1 photo prête dans le Labo." else "$done photos prêtes dans le Labo."
        } else "$done prête(s), $failed en échec (voir le Labo)."
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_more)
            .setContentTitle("PixR : développement terminé")
            .setContentText(text)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try {
            nm.notify(4242, n)
        } catch (_: SecurityException) {
        }
    }
}

/**
 * Relais en arrière-plan : quand l'application n'est plus à l'écran, WorkManager reprend la file du Labo.
 * Le traitement lui-même est fait par [LaboProcessor] (même file, même verrou que dans l'application).
 */
class PixRDevelopWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.Default) {
        val r = LaboProcessor.drain(applicationContext)
        if (r.paused) Result.retry() else Result.success(workDataOf("done" to r.done, "failed" to r.failed))
    }
}
