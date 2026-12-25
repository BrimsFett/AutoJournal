package com.autojournal.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import android.widget.Toast
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

class AutoJournalWidget : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (widgetId in appWidgetIds) {
            updateWidget(context, appWidgetManager, widgetId)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_PLUS_100) {
            val prefs = context.getSharedPreferences(ReminderWorker.PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_WIDGET_JSON, null)
            val carId = try {
                if (raw != null) JSONObject(raw).optString("carId", "") else ""
            } catch (_: Exception) {
                ""
            }
            val currentDelta = prefs.getInt(KEY_PENDING_DELTA_KM, 0)
            prefs.edit()
                .putString(KEY_PENDING_DELTA_CAR_ID, carId)
                .putInt(KEY_PENDING_DELTA_KM, currentDelta + 100)
                .apply()

            updateAllWidgets(context)
            Toast.makeText(context, "АвтоЖурнал: +100 км", Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        const val ACTION_PLUS_100 = "com.autojournal.app.ACTION_WIDGET_PLUS_100"
        const val KEY_WIDGET_JSON = "widget_payload_json"
        const val KEY_PENDING_DELTA_KM = "widget_pending_delta_km"
        const val KEY_PENDING_DELTA_CAR_ID = "widget_pending_delta_car_id"

        fun updateAllWidgets(context: Context) {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, AutoJournalWidget::class.java))
            if (ids != null && ids.isNotEmpty()) {
                for (id in ids) {
                    updateWidget(context, mgr, id)
                }
            }
        }

        private fun updateWidget(context: Context, mgr: AppWidgetManager, widgetId: Int) {
            val views = RemoteViews(context.packageName, R.layout.widget_autojournal)
            val prefs = context.getSharedPreferences(ReminderWorker.PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_WIDGET_JSON, null)
            val pendingDelta = prefs.getInt(KEY_PENDING_DELTA_KM, 0)

            var carName = "АвтоЖурнал"
            var mileageText = "Откройте приложение"
            var oilText = "—"
            var oilColor = 0xFF9AA3B2.toInt()
            var osagoText = "—"
            var osagoColor = 0xFF9AA3B2.toInt()

            if (!raw.isNullOrBlank()) {
                try {
                    val obj = JSONObject(raw)
                    val name = obj.optString("carName", "Автомобиль").ifBlank { "Автомобиль" }
                    val plate = obj.optString("plate", "").trim()
                    carName = if (plate.isNotBlank()) "$name • $plate" else name

                    val baseMileage = obj.optInt("mileage", 0)
                    val liveMileage = baseMileage + pendingDelta
                    mileageText = "${formatKm(liveMileage)} км"

                    val oilLast = obj.optInt("engineOilLast", 0)
                    val oilInt = obj.optInt("engineOilInterval", 7500).coerceAtLeast(500)
                    val oilRemain = (oilLast + oilInt) - liveMileage

                    if (oilRemain <= 0) {
                        oilText = if (oilRemain == 0) "Пора менять" else "-${formatKm(-oilRemain)} км"
                        oilColor = 0xFFEF4444.toInt()
                    } else {
                        oilText = "${formatKm(oilRemain)} км"
                        oilColor = if (oilRemain < oilInt * 0.15) 0xFFF59E0B.toInt() else 0xFF10B981.toInt()
                    }

                    val osagoEnd = obj.optString("osagoEndDate", "")
                    if (osagoEnd.isNotBlank()) {
                        val days = diffDaysFromToday(osagoEnd)
                        if (days != null) {
                            when {
                                days < 0 -> {
                                    osagoText = "Просрочен"
                                    osagoColor = 0xFFEF4444.toInt()
                                }
                                days == 0 -> {
                                    osagoText = "Сегодня!"
                                    osagoColor = 0xFFEF4444.toInt()
                                }
                                days <= 7 -> {
                                    osagoText = "$days дн."
                                    osagoColor = 0xFFEF4444.toInt()
                                }
                                days <= 30 -> {
                                    osagoText = "$days дн."
                                    osagoColor = 0xFFF59E0B.toInt()
                                }
                                else -> {
                                    osagoText = "$days дн."
                                    osagoColor = 0xFF10B981.toInt()
                                }
                            }
                        }
                    } else {
                        osagoText = "Не задан"
                        osagoColor = 0xFF687385.toInt()
                    }
                } catch (_: Exception) {
                }
            }

            views.setTextViewText(R.id.tv_widget_car, carName)
            views.setTextViewText(R.id.tv_widget_mileage, mileageText)
            views.setTextViewText(R.id.tv_widget_oil, oilText)
            views.setTextColor(R.id.tv_widget_oil, oilColor)
            views.setTextViewText(R.id.tv_widget_osago, osagoText)
            views.setTextColor(R.id.tv_widget_osago, osagoColor)

            // Клик по телу виджета или кнопке «Открыть» запускает приложение
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openPending = PendingIntent.getActivity(
                context,
                widgetId * 10 + 1,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_root, openPending)
            views.setOnClickPendingIntent(R.id.btn_widget_open, openPending)

            // Клик по кнопке «+100 км»
            val plusIntent = Intent(context, AutoJournalWidget::class.java).apply {
                action = ACTION_PLUS_100
            }
            val plusPending = PendingIntent.getBroadcast(
                context,
                widgetId * 10 + 2,
                plusIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.btn_widget_plus100, plusPending)

            mgr.updateAppWidget(widgetId, views)
        }

        private fun formatKm(value: Int): String {
            val s = value.toString()
            val sb = StringBuilder()
            for (i in s.indices) {
                val rev = s.length - i
                if (i > 0 && rev % 3 == 0) sb.append(' ')
                sb.append(s[i])
            }
            return sb.toString()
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
