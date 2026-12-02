// SPDX-License-Identifier: AGPL-3.0-only
package dev.peleng.app.nav

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import dev.peleng.app.MainActivity
import dev.peleng.app.R
import dev.peleng.app.ui.TrustStateUi
import kotlin.math.roundToInt

/** Builds the 64 dp compass notification. RemoteViews cannot animate, so the
 * arrow is a rotated bitmap refreshed at most once per second. */
object CompassNotification {
    const val CHANNEL_ID = "navigation"
    const val NOTIFICATION_ID = 41

    fun build(ctx: Context, snap: NavSnapshot, bearingDeg: Double, distanceM: Double?): Notification {
        val trust = TrustStateUi.of(snap.state)
        val rv = RemoteViews(ctx.packageName, R.layout.notification_compass)
        rv.setImageViewBitmap(R.id.compass_arrow, arrow(trust, bearingDeg.toFloat()))
        val az = ((bearingDeg % 360.0 + 360.0) % 360.0).roundToInt()
        val dist = distanceM?.let { formatDistance(it) } ?: "—"
        rv.setTextViewText(R.id.compass_line1, "$az\u00B0  ·  $dist  ·  ${trustRole(snap.state)}")
        rv.setTextViewText(R.id.compass_line2, snap.destinationName ?: "ПЕЛЕНГ · ${trust.label}")
        rv.setTextColor(R.id.compass_line1, trust.color.toArgb())
        rv.setTextColor(R.id.compass_line2, Color.parseColor("#8A8A8A"))

        val stop = PendingIntent.getService(
            ctx,
            1,
            Intent(ctx, NavigationService::class.java).setAction(NavigationService.ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        rv.setOnClickPendingIntent(R.id.compass_stop, stop)

        val open = PendingIntent.getActivity(
            ctx,
            2,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        rv.setOnClickPendingIntent(R.id.compass_fix, open)

        return NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_peleng)
            .setCustomContentView(rv)
            .setCustomBigContentView(rv)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(open)
            .build()
    }

    fun channel(ctx: Context) {
        val mgr = ctx.getSystemService(android.app.NotificationManager::class.java)
        val ch = android.app.NotificationChannel(
            CHANNEL_ID,
            "Навигация",
            android.app.NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Компас и состояние позиции"
            enableVibration(false)
        }
        mgr.createNotificationChannel(ch)
    }

    private fun trustRole(state: Int): String = when (state) {
        4 -> "TRUSTED"
        3 -> "DEGRADED"
        2 -> "DR"
        1 -> "HOLD"
        else -> "LOST"
    }

    private fun formatDistance(m: Double): String =
        if (m >= 1000) String.format("%.1f КМ", m / 1000.0) else "${m.roundToInt()} М"

    private fun arrow(trust: TrustStateUi, bearing: Float): Bitmap {
        val size = 96
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = trust.color.toArgb()
            style = Paint.Style.FILL
        }
        val path = Path().apply {
            moveTo(size / 2f, 10f)
            lineTo(size / 2f + 20f, size - 18f)
            lineTo(size / 2f, size - 32f)
            lineTo(size / 2f - 20f, size - 18f)
            close()
        }
        canvas.save()
        canvas.rotate(bearing, size / 2f, size / 2f)
        canvas.drawPath(path, paint)
        canvas.restore()
        return bmp
    }
}

private fun androidx.compose.ui.graphics.Color.toArgb(): Int = Color.argb(
    (alpha * 255).roundToInt(),
    (red * 255).roundToInt(),
    (green * 255).roundToInt(),
    (blue * 255).roundToInt(),
)
