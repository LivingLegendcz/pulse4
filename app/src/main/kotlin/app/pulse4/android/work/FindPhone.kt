package app.pulse4.android.work

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import androidx.core.app.NotificationCompat
import app.pulse4.android.R
import app.pulse4.android.ui.MainActivity
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable

/**
 * Zvonění telefonu, který hledají hodinky. Zvoní systém jako u budíku přes naléhavé oznámení: aplikace na pozadí sama
 * přehrávat nesmí. Skončí klepnutím, odsunutím, na pokyn hodinek nebo po ohlášené době.
 */
internal object FindPhone {
    private const val TAG = "FindPhone"
    private const val CHANNEL_ID = "pulse4_find_phone"
    private const val NOTIFICATION_ID = 4113
    private const val MS_PER_S = 1000L

    fun ring(context: Context, seconds: Int) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(channel(context))
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(context.getString(R.string.play_find_title))
            .setContentText(context.getString(R.string.play_find_text))
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setTimeoutAfter(seconds * MS_PER_S)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
            .apply { flags = flags or Notification.FLAG_INSISTENT }
        runCatchingCancellable { nm.notify(NOTIFICATION_ID, notification) }.onFailure { PLog.w(TAG, it) { "cannot ring" } }
    }

    fun stop(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }

    private fun channel(context: Context) = NotificationChannel(
        CHANNEL_ID, context.getString(R.string.play_find_channel_name), NotificationManager.IMPORTANCE_HIGH,
    ).apply {
        description = context.getString(R.string.play_find_channel_description)
        enableVibration(true)
        val sound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM) ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        setSound(sound, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
    }
}
