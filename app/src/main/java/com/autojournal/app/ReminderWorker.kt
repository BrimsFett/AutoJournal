package com.autojournal.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.TimeUnit

class ReminderWorker(
    context: Context,
    params: WorkerParameters
) : Worker(context, params) {

    override fun doWork(): Result {
        // Заодно обновляем виджет (чтобы остаток дней ОСАГО всегда был свежим)
        try {
            AutoJournalWidget.updateAllWidgets(applicationContext)
        } catch (_: Exception) {
        }

        val prefs = applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_REMINDER_JSON, null) ?: return Result.success()

        try {
            val root = JSONObject(raw)
            if (!root.optBoolean("pushEnabled", true)) return Result.success()

            val mileageRemindDays = root.optInt("mileageRemindDays", 14).coerceAtLeast(1)
            val cars = root.optJSONArray("cars") ?: return Result.success()
            val todayKey = todayDateStr()
            val nowMs = System.currentTimeMillis()

            for (i in 0 until cars.length()) {
                val car = cars.optJSONObject(i) ?: continue
                val carId = car.optString("id", "car_$i")
                val carName = car.optString("name", "Автомобиль").ifBlank { "Автомобиль" }

                // 1. Проверка срока ОСАГО
                val osagoEnd = car.optString("osagoEndDate", "")
                if (osagoEnd.isNotBlank()) {
                    val daysLeft = diffDaysFromToday(osagoEnd)
                    if (daysLeft != null) {
                        val shouldNotifyOsago = daysLeft in listOf(30, 14, 7, 3, 1, 0) ||
                            (daysLeft < 0 && (-daysLeft % 7 == 1))
                        if (shouldNotifyOsago) {
                            val dedupKey = "osago_notif_${carId}_${todayKey}"
                            if (!prefs.getBoolean(dedupKey, false)) {
                                val title = when {
                                    daysLeft < 0 -> "Полис ОСАГО просрочен!"
                                    daysLeft == 0 -> "Полис ОСАГО истекает сегодня!"
                                    else -> "Скоро истекает ОСАГО ($daysLeft дн.)"
                                }
                                val body = "$carName: проверьте и продлите полис ОСАГО (до $osagoEnd)."
                                postNotification(
                                    applicationContext,
                                    (1000 + i * 10 + 1),
                                    title,
                                    body
                                )
                                prefs.edit().putBoolean(dedupKey, true).apply()
                            }
                        }
                    }
                }

                // 2. Проверка давности обновления пробега
                val lastKmDate = car.optString("lastMileageUpdatedAt", "")
                if (lastKmDate.isNotBlank()) {
                    val diff = diffDaysFromToday(lastKmDate)
                    if (diff != null) {
                        val daysSince = -diff
                        if (daysSince >= mileageRemindDays) {
                            val lastSentKey = "km_notif_ts_$carId"
                            val lastSentMs = prefs.getLong(lastSentKey, 0L)
                            val sevenDaysMs = 7L * 24L * 60L * 60L * 1000L
                            if (nowMs - lastSentMs >= sevenDaysMs) {
                                val title = "Пора обновить пробег — $carName"
                                val body = "Вы не обновляли пробег уже $daysSince дн. Загляните в АвтоЖурнал, чтобы счётчики масла и ТО оставались точными."
                                postNotification(
                                    applicationContext,
                                    (1000 + i * 10 + 2),
                                    title,
                                    body
                                )
                                prefs.edit().putLong(lastSentKey, nowMs).apply()
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }

        return Result.success()
    }

    companion object {
        const val PREFS_NAME = "autojournal_prefs"
        const val KEY_REMINDER_JSON = "reminder_payload_json"
        private const val WORK_NAME = "autojournal_periodic_reminders"
        private const val CHANNEL_ID = "autojournal_reminders"

        fun schedule(context: Context, enabled: Boolean) {
            val wm = WorkManager.getInstance(context)
            if (!enabled) {
                wm.cancelUniqueWork(WORK_NAME)
                return
            }
            val req = PeriodicWorkRequestBuilder<ReminderWorker>(12, TimeUnit.HOURS)
                .build()
            wm.enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                req
            )
        }

        fun sendTestNotification(context: Context) {
            postNotification(
                context,
                999,
                "АвтоЖурнал: уведомления работают",
                "Напоминания по сроку ОСАГО и обновлению пробега активны."
            )
        }

        fun postNotification(context: Context, id: Int, title: String, text: String) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) return
            }

            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Напоминания АвтоЖурнала",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "Уведомления о сроке ОСАГО и обновлении пробега"
                }
                nm.createNotificationChannel(channel)
            }

            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val pendingIntent = PendingIntent.getActivity(context, id, openIntent, flags)

            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()

            nm.notify(id, notification)
        }

        private fun todayDateStr(): String {
            val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            return sdf.format(Calendar.getInstance().time)
        }

        private fun diffDaysFromToday(isoDate: String): Int? {
            return try {
                val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
                sdf.isLenient = false
                val targetDate = sdf.parse(isoDate) ?: return null

                val todayCal = Calendar.getInstance().apply {
                    set(Calendar.HOUR_OF_DAY, 0)
                    set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                val targetCal = Calendar.getInstance().apply {
                    time = targetDate
                    set(Calendar.HOUR_OF_DAY, 0)
                    set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                val diffMs = targetCal.timeInMillis - todayCal.timeInMillis
                Math.round(diffMs.toDouble() / 86_400_000.0).toInt()
            } catch (_: Exception) {
                null
            }
        }
    }
}
