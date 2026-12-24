package com.tailscale.ipn

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat

class DshReminderReceiver : BroadcastReceiver() {
  companion object {
    const val CHANNEL_ID = "dsh_login_reminder"
    private const val DAY_MS = 24L * 60 * 60 * 1000L
    private const val COOKIE_TTL_MS = 30L * DAY_MS

    /**
     * 按 30 天 Cookie 寿命排期：到期前 7 天、前 1 天各提醒一次（外加到期当日提示）。
     * 使用 setAndAllowWhileIdle，不需要精确闹钟权限；重复调用会覆盖旧闹钟不会重复触发。
     */
    fun scheduleAll(context: Context, issuedAt: Long) {
      val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
      val now = System.currentTimeMillis()
      val expiry = issuedAt + COOKIE_TTL_MS

      val slots =
          listOf(
              Triple(101, expiry - 7 * DAY_MS, 7),
              Triple(102, expiry - 1 * DAY_MS, 1),
              Triple(103, expiry, 0),
          )
      for ((code, triggerAt, daysLeft) in slots) {
        val pi = buildPendingIntent(context, code, issuedAt, daysLeft)
        am.cancel(pi)
        if (triggerAt > now + 60_000L) {
          try {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
          } catch (_: Exception) {
            // 个别 ROM 限制闹钟时静默忽略，下次打开 App 会重新排期
          }
        }
      }
    }

    private fun buildPendingIntent(
        context: Context,
        requestCode: Int,
        issuedAt: Long,
        daysLeft: Int,
    ): PendingIntent {
      val intent =
          Intent(context, DshReminderReceiver::class.java).apply {
            data = Uri.parse("dshhub://remind/$requestCode")
            putExtra("issuedAt", issuedAt)
            putExtra("daysLeft", daysLeft)
          }
      return PendingIntent.getBroadcast(
          context,
          requestCode,
          intent,
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    }
  }

  override fun onReceive(context: Context, intent: Intent) {
    try {
      val prefs = context.getSharedPreferences(DshWebActivity.PREFS, Context.MODE_PRIVATE)
      val expectedIssued = prefs.getLong(DshWebActivity.KEY_COOKIE_ISSUED_AT, 0L)
      val issuedAt = intent.getLongExtra("issuedAt", 0L)
      // 若用户已经重新登录换过 Cookie，旧闹钟直接忽略
      if (issuedAt <= 0L || issuedAt != expectedIssued) return

      if (Build.VERSION.SDK_INT >= 33 &&
          context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
              PackageManager.PERMISSION_GRANTED) {
        return
      }

      val nm = context.getSystemService(NotificationManager::class.java) ?: return
      if (Build.VERSION.SDK_INT >= 26) {
        val channel =
            NotificationChannel(
                CHANNEL_ID,
                "DSH 登录续期提醒",
                NotificationManager.IMPORTANCE_DEFAULT,
            )
        channel.description = "DSH 登录 Cookie 到期前 7 天与 1 天提醒"
        nm.createNotificationChannel(channel)
      }

      val daysLeft = intent.getIntExtra("daysLeft", 1)
      val title =
          when (daysLeft) {
            7 -> "DSH 登录将在约 7 天后到期"
            1 -> "DSH 登录将在约 1 天后到期"
            else -> "DSH 登录 Cookie 已到期"
          }
      val body = "点击此通知打开 App，在原生页点「扫码登录」扫一下电脑上的二维码即可续期（手机无需打字）。"

      val openIntent =
          Intent(context, DshWebActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            putExtra("openNative", true)
          }
      val contentPi =
          PendingIntent.getActivity(
              context,
              daysLeft + 200,
              openIntent,
              PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
          )

      val notification =
          NotificationCompat.Builder(context, CHANNEL_ID)
              .setSmallIcon(R.mipmap.ic_launcher)
              .setContentTitle(title)
              .setContentText(body)
              .setStyle(NotificationCompat.BigTextStyle().bigText(body))
              .setAutoCancel(true)
              .setContentIntent(contentPi)
              .setPriority(NotificationCompat.PRIORITY_DEFAULT)
              .build()

      nm.notify(daysLeft, notification)
    } catch (_: Exception) {
      // 通知失败不影响 App 其他功能
    }
  }
}
