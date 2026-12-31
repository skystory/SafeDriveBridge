package com.optech.safedrivebridge

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * 주행 중 OPTECH 연결이 끊겼을 때 소리·진동 알림을 띄운다.
 * 송신 중 알림(소리 없음)과 채널이 달라, 휴대폰의 알림 설정에서 소리와 진동을 따로 바꿀 수 있다.
 */
class OptechLossNotifier(private val context: Context) {
    private val notificationManager: NotificationManager? =
        context.getSystemService(NotificationManager::class.java)

    fun createChannel() {
        val lossAlertChannel = NotificationChannel(
            CHANNEL_ID,
            "주행 중 OPTECH 연결 끊김",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            enableVibration(true)
            vibrationPattern = VIBRATION_PATTERN_MS
        }
        notificationManager?.createNotificationChannel(lossAlertChannel)
    }

    fun showLost() {
        show(
            titleText = "OPTECH 연결 끊김",
            bodyText  = "안전정보가 전달되지 않아 카메라 감속이 안 될 수 있습니다.",
            isSilent  = false,
            timeoutMs = null
        )
    }

    /** 끊김 알림을 소리 없이 "다시 연결됨"으로 바꾸고 잠시 뒤 지운다 */
    fun showRecovered(lostMs: Long) {
        show(
            titleText = "OPTECH 다시 연결됨",
            bodyText  = "${DriveSummary.formatDuration(lostMs)} 동안 끊겼습니다.",
            isSilent  = true,
            timeoutMs = RECOVERED_SHOWN_MS
        )
    }

    fun cancel() {
        notificationManager?.cancel(NOTIFICATION_ID)
    }

    private fun show(titleText: String, bodyText: String, isSilent: Boolean, timeoutMs: Long?) {
        if (notificationManager?.areNotificationsEnabled() == false) {
            BridgeLog.d("[OPTECH] 알림 권한이 꺼져 있어 '$titleText' 알림을 띄우지 못함")
            return
        }
        val openAppPendingIntent = PendingIntent.getActivity(
            context,
            REQUEST_CODE_OPEN_APP,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val lossNotificationBuilder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_safedrive)
            .setColor(ContextCompat.getColor(context, R.color.accent_blue))
            .setContentTitle(titleText)
            .setContentText(bodyText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bodyText))
            .setSilent(isSilent)
            .setAutoCancel(true)
            .setContentIntent(openAppPendingIntent)
        if (timeoutMs != null) lossNotificationBuilder.setTimeoutAfter(timeoutMs)
        try {
            notificationManager?.notify(NOTIFICATION_ID, lossNotificationBuilder.build())
        } catch (_: SecurityException) {
        }
    }

    companion object {
        private const val CHANNEL_ID = "SafeDriveOptechLossAlert"
        private const val NOTIFICATION_ID = 1003
        private const val REQUEST_CODE_OPEN_APP = 4
        private const val RECOVERED_SHOWN_MS = 10_000L
        private val VIBRATION_PATTERN_MS = longArrayOf(0L, 400L, 200L, 400L)
    }
}
