package com.phoneuse.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import com.phoneuse.service.PhoneUseAccessibilityService
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.HttpURLConnection
import java.net.URL

object InstantActions {
    private const val CHANNEL_NORMAL = "openphoneuse_notice_normal"
    private const val CHANNEL_URGENT = "openphoneuse_notice_urgent"

    @Volatile
    private var activeRingtone: Ringtone? = null

    private fun contextOrNull(): Context? =
        PhoneUseAccessibilityService.instance?.applicationContext

    fun setInstantAlarm(
        hour: Int?,
        minute: Int?,
        secondsFromNow: Int?,
        label: String?,
        ringNow: Boolean,
        stopRing: Boolean,
    ): String {
        if (stopRing) {
            runCatching { activeRingtone?.stop() }
            activeRingtone = null
            return "OK: Dering alarm instan dihentikan."
        }

        val ctx = contextOrNull()
            ?: return "ERROR: Layanan Aksesibilitas OpenPhoneUse belum aktif. Aktifkan dulu di Pengaturan HP."

        if (ringNow) {
            return runCatching {
                activeRingtone?.stop()
                val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                val ringtone = RingtoneManager.getRingtone(ctx, uri)
                    ?: return "ERROR: Nada dering alarm tidak ditemukan."
                ringtone.audioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    ringtone.isLooping = true
                }
                ringtone.play()
                activeRingtone = ringtone
                sendNotice(
                    title = label?.takeIf { it.isNotBlank() } ?: "Alarm Instan",
                    message = "Alarm sedang berbunyi sekarang.",
                    urgent = true,
                )
                "OK: Alarm instan sedang berbunyi sekarang."
            }.getOrElse { "ERROR: Gagal membunyikan alarm: ${it.message}" }
        }

        if (secondsFromNow != null && secondsFromNow > 0) {
            return runCatching {
                val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                    putExtra(AlarmClock.EXTRA_LENGTH, secondsFromNow)
                    putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    if (!label.isNullOrBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(intent)
                "OK: Timer/alarm instan disetel untuk $secondsFromNow detik lagi."
            }.getOrElse { "ERROR: Gagal menyetel timer: ${it.message}" }
        }

        if (hour == null || hour !in 0..23) {
            return "ERROR: Berikan hour (0-23), seconds_from_now (>0), atau ring_now=true."
        }
        val min = (minute ?: 0).coerceIn(0, 59)
        return runCatching {
            val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, hour)
                putExtra(AlarmClock.EXTRA_MINUTES, min)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                if (!label.isNullOrBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
            val hh = hour.toString().padStart(2, '0')
            val mm = min.toString().padStart(2, '0')
            "OK: Alarm disetel pukul $hh:$mm${if (!label.isNullOrBlank()) " ($label)" else ""}."
        }.getOrElse { "ERROR: Gagal menyetel alarm: ${it.message}" }
    }

    fun sendNotice(title: String, message: String, urgent: Boolean): String {
        val ctx = contextOrNull()
            ?: return "ERROR: Layanan Aksesibilitas OpenPhoneUse belum aktif. Aktifkan dulu di Pengaturan HP."
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return "ERROR: NotificationManager tidak tersedia."

        val channelId = if (urgent) CHANNEL_URGENT else CHANNEL_NORMAL
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                if (urgent) "Notifikasi Penting AI" else "Notifikasi AI",
                if (urgent) NotificationManager.IMPORTANCE_HIGH else NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                enableVibration(urgent)
            }
            nm.createNotificationChannel(channel)
        }

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(ctx, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(ctx)
        }

        val notification = builder
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title.ifBlank { "OpenPhoneUse Notice" })
            .setContentText(message)
            .setStyle(Notification.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .build()

        return runCatching {
            val id = (System.currentTimeMillis() and 0x7FFFFFFF).toInt()
            nm.notify(id, notification)
            "OK: Notifikasi '$title' berhasil ditampilkan."
        }.getOrElse { "ERROR: Gagal menampilkan notifikasi: ${it.message}" }
    }

    fun sendEmail(to: String, subject: String, body: String, webhookUrl: String?): String {
        if (!webhookUrl.isNullOrBlank()) {
            return runCatching {
                val payload = buildJsonObject {
                    put("to", to)
                    put("subject", subject)
                    put("body", body)
                }.toString()
                val conn = (URL(webhookUrl.trim()).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 15_000
                    readTimeout = 15_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                }
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                conn.disconnect()
                if (code in 200..299) {
                    "OK: Email berhasil dikirim via webhook ke $to (HTTP $code)."
                } else {
                    "ERROR: Webhook mengembalikan HTTP $code."
                }
            }.getOrElse { "ERROR: Gagal mengirim email via webhook: ${it.message}" }
        }

        val ctx = contextOrNull()
            ?: return "ERROR: Layanan Aksesibilitas OpenPhoneUse belum aktif. Aktifkan dulu di Pengaturan HP."
        return runCatching {
            val intent = Intent(Intent.ACTION_SENDTO).apply {
                data = Uri.parse("mailto:")
                putExtra(Intent.EXTRA_EMAIL, arrayOf(to))
                putExtra(Intent.EXTRA_SUBJECT, subject)
                putExtra(Intent.EXTRA_TEXT, body)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
            "OK: Aplikasi email dibuka dengan tujuan $to dan isi pesan siap kirim. Jika perlu, ketuk tombol Kirim di layar."
        }.getOrElse { "ERROR: Tidak bisa membuka aplikasi email: ${it.message}" }
    }
}
