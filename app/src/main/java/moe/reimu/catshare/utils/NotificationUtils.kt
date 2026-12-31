package moe.reimu.catshare.utils

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.widget.Toast
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import moe.reimu.catshare.R
import moe.reimu.catshare.services.NotificationDismissReceiver
import java.util.concurrent.ConcurrentHashMap

object NotificationUtils {
    const val RECEIVER_FG_CHAN_ID = "RECEIVER_FG"
    const val SENDER_CHAN_ID = "SENDER"
    const val RECEIVER_CHAN_ID = "RECEIVER"
    const val OTHER_CHAN_ID = "OTHER"

    const val GATT_SERVER_FG_ID = 1
    const val RECEIVER_FG_ID = 2
    const val SENDER_FG_ID = 3
    const val RECEIVER_LIVE_ID = 4

    fun createChannels(context: Context) {
        val manager = NotificationManagerCompat.from(context)

        val channels = listOf(
            NotificationChannelCompat.Builder(
                RECEIVER_FG_CHAN_ID,
                NotificationManagerCompat.IMPORTANCE_LOW
            ).setName("Receiver persistent notification (can be disabled)").build(),
            NotificationChannelCompat.Builder(
                SENDER_CHAN_ID,
                NotificationManagerCompat.IMPORTANCE_HIGH
            ).setName("Sending files").build(),
            NotificationChannelCompat.Builder(
                RECEIVER_CHAN_ID,
                NotificationManagerCompat.IMPORTANCE_HIGH
            ).setName("Receiving files").build(),
            NotificationChannelCompat.Builder(
                OTHER_CHAN_ID,
                NotificationManagerCompat.IMPORTANCE_DEFAULT
            ).setName("Other notifications").build(),
        )

        manager.createNotificationChannelsCompat(channels)
    }

    fun showBusyToast(context: Context) {
        Toast.makeText(context, R.string.app_busy_toast, Toast.LENGTH_LONG).show()
    }

    fun showBluetoothToast(context: Context) {
        Toast.makeText(context, R.string.bluetooth_disabled, Toast.LENGTH_LONG).show()
    }

    fun showWifiToast(context: Context) {
        Toast.makeText(context, R.string.wifi_disabled, Toast.LENGTH_LONG).show()
    }

    /**
     * Enables Android 16 (API 36) native Live Updates (promoted ongoing notifications / capsule)
     * when supported, and falls back to standard progress notifications on older Android versions.
     */
    fun applyLiveUpdateProgress(
        builder: NotificationCompat.Builder,
        progressPercent: Int?,
        shortCriticalText: String? = null
    ): NotificationCompat.Builder {
        builder.setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            builder.setRequestPromotedOngoing(true)
            if (!shortCriticalText.isNullOrBlank()) {
                builder.setShortCriticalText(shortCriticalText)
            }
            if (progressPercent != null) {
                val clamped = progressPercent.coerceIn(0, 100)
                val style = NotificationCompat.ProgressStyle()
                    .setStyledByProgress(true)
                    .setProgress(clamped)
                    .setProgressSegments(
                        listOf(NotificationCompat.ProgressStyle.Segment(100))
                    )
                builder.setStyle(style)
            }
        } else if (progressPercent != null) {
            builder.setProgress(100, progressPercent.coerceIn(0, 100), false)
        } else {
            builder.setProgress(0, 0, true)
        }

        return builder
    }

    /**
     * Enables Android 16 (API 36) native Live Updates for incoming transfer confirmation alerts.
     * Note: BigPictureStyle disqualifies a notification from promotion on API 36+, so callers
     * should only attach BigPictureStyle on older Android versions.
     */
    fun applyLiveUpdateIncoming(
        builder: NotificationCompat.Builder,
        shortCriticalText: String
    ): NotificationCompat.Builder {
        builder.setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            builder.setRequestPromotedOngoing(true)
            if (shortCriticalText.isNotBlank()) {
                builder.setShortCriticalText(shortCriticalText)
            }
        }
        return builder
    }

    /**
     * Promotes a terminal status notification (completed / failed / cancelled) into an Android 16+
     * Live Update capsule. Pass timeoutMs = null to keep it visible until tapped by the user.
     */
    fun applyLiveUpdateStatus(
        builder: NotificationCompat.Builder,
        shortCriticalText: String,
        timeoutMs: Long? = 8_000L
    ): NotificationCompat.Builder {
        builder.setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
        if (timeoutMs != null) {
            builder.setTimeoutAfter(timeoutMs)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            builder.setOngoing(true)
                .setRequestPromotedOngoing(true)
            if (shortCriticalText.isNotBlank()) {
                builder.setShortCriticalText(shortCriticalText)
            }
        }
        return builder
    }

    private val badgeCache = ConcurrentHashMap<Long, Bitmap>()

    /**
     * Renders a crisp circular badge bitmap (white icon on colored circle) for use as
     * notification largeIcon on skins like ColorOS 17 that prefer largeIcon/app icon over smallIcon.
     */
    fun getStatusBadgeBitmap(
        context: Context,
        @DrawableRes iconRes: Int,
        @ColorInt bgColor: Int
    ): Bitmap? {
        val key = (iconRes.toLong() shl 32) or (bgColor.toLong() and 0xFFFFFFFFL)
        badgeCache[key]?.let { return it }

        val size = 128
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bgColor }
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)

        val drawable = ContextCompat.getDrawable(context, iconRes)?.mutate() ?: return null
        DrawableCompat.setTint(drawable, Color.WHITE)
        val pad = (size * 0.24f).toInt()
        // Optical vertical centering: a triangle's visual center of mass sits lower than its box center.
        val yOffset = if (iconRes == R.drawable.ic_warning) -(size * 0.05f).toInt() else 0
        drawable.setBounds(pad, pad + yOffset, size - pad, size - pad + yOffset)
        drawable.draw(canvas)

        badgeCache[key] = bitmap
        return bitmap
    }

    /**
     * Attaches a content intent that dismisses the notification immediately on tap.
     * Needed because setAutoCancel(true) only fires when a contentIntent is present.
     */
    fun attachDismissOnTap(
        context: Context,
        builder: NotificationCompat.Builder,
        notificationId: Int
    ): NotificationCompat.Builder {
        val dismissIntent = Intent(context, NotificationDismissReceiver::class.java).apply {
            putExtra(NotificationDismissReceiver.EXTRA_NOTIFICATION_ID, notificationId)
        }
        val pi = PendingIntent.getBroadcast(
            context,
            notificationId,
            dismissIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return builder.setContentIntent(pi)
    }
}