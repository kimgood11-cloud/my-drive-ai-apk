package com.personal.driveai

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

class BluetoothReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BluetoothDevice.ACTION_ACL_CONNECTED) return

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val btAutoEnabled = prefs.getBoolean("bt_auto", false)
        if (!btAutoEnabled) return

        val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }

        val deviceName = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
                    device?.name ?: ""
                } else ""
            } else {
                @Suppress("MissingPermission")
                device?.name ?: ""
            }
        } catch (_: SecurityException) {
            ""
        }

        val keyword = prefs.getString("bt_keyword", "")?.trim().orEmpty()
        if (keyword.isNotEmpty() && !deviceName.contains(keyword, ignoreCase = true)) {
            return
        }

        val label = if (deviceName.isNotEmpty()) deviceName else "차량 블루투스"
        showDriveNotification(context, label)
    }

    companion object {
        const val PREFS_NAME = "drive_ai_prefs"
        private const val CHANNEL_ID = "drive_ai_bt_channel"

        fun showDriveNotification(context: Context, deviceLabel: String) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) return
            }

            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val title = prefs.getString("next_title", "")?.trim().orEmpty()
            val place = prefs.getString("next_place", "")?.trim().orEmpty()
            val navi = prefs.getString("pref_navi_name", "네이버 길찾기").orEmpty()

            val bodyText = if (place.isNotEmpty()) {
                "다음 일정: $title ($place) · 터치하면 $navi 출발 브리핑"
            } else {
                "$deviceLabel 연결됨 · 터치해서 마이 드라이브 AI 열기"
            }

            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "차량 블루투스 자동 알림",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "차량 블루투스 연결 시 다음 일정과 길찾기를 알려줍니다."
            }
            nm.createNotificationChannel(channel)

            val launchIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra("from_bt_alert", true)
            }

            val pendingIntent = PendingIntent.getActivity(
                context,
                1001,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_directions)
                .setContentTitle("🚗 $deviceLabel 연결됨")
                .setContentText(bodyText)
                .setStyle(NotificationCompat.BigTextStyle().bigText(bodyText))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()

            nm.notify(2001, notification)
        }
    }
}
