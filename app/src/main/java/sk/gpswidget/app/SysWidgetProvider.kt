package sk.gpswidget.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.RemoteViews

class SysWidgetProvider : AppWidgetProvider() {

    companion object {
        const val ACTION_FORCE_RESTART = "sk.gpswidget.app.ACTION_FORCE_RESTART"

        fun startMonitorService(context: Context, forceReset: Boolean = false) {
            val intent = Intent(context, SysMonitorService::class.java).apply {
                if (forceReset) putExtra("force_reset", true)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Exception) {
            }
        }

        fun attachClickRefresh(context: Context, views: RemoteViews) {
            val serviceIntent = Intent(context, SysMonitorService::class.java).apply {
                putExtra("force_reset", true)
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(context, 201, serviceIntent, flags)
            } else {
                PendingIntent.getService(context, 201, serviceIntent, flags)
            }
            views.setOnClickPendingIntent(R.id.widget_root, pendingIntent)
        }

        fun showRefreshFeedback(context: Context) {
            val appWidgetManager = AppWidgetManager.getInstance(context)
            val componentName = ComponentName(context, SysWidgetProvider::class.java)
            val appWidgetIds = appWidgetManager.getAppWidgetIds(componentName)

            for (appWidgetId in appWidgetIds) {
                val views = RemoteViews(context.packageName, R.layout.sys_widget_layout)
                views.setTextViewText(R.id.txt_cpu, "...")
                views.setTextViewText(R.id.txt_temp, "...")
                attachClickRefresh(context, views)
                appWidgetManager.updateAppWidget(appWidgetId, views)
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_FORCE_RESTART -> {
                showRefreshFeedback(context)
                startMonitorService(context, forceReset = true)
            }
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_USER_PRESENT,
            Intent.ACTION_SCREEN_ON,
            "android.intent.action.QUICKBOOT_POWERON" -> {
                startMonitorService(context, forceReset = true)
            }
        }
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (appWidgetId in appWidgetIds) {
            val views = RemoteViews(context.packageName, R.layout.sys_widget_layout)
            attachClickRefresh(context, views)
            appWidgetManager.updateAppWidget(appWidgetId, views)
        }
        startMonitorService(context, forceReset = false)
    }

    override fun onDisabled(context: Context) {
        context.stopService(Intent(context, SysMonitorService::class.java))
    }
}
