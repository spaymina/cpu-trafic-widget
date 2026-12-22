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
            val clickIntent = Intent(context, SysWidgetProvider::class.java).apply {
                action = ACTION_FORCE_RESTART
            }
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                201,
                clickIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            // Kliknutie na ľubovoľnú časť widgetu okamžite reštartuje meranie
            views.setOnClickPendingIntent(R.id.txt_cpu, pendingIntent)
            views.setOnClickPendingIntent(R.id.txt_temp, pendingIntent)
            views.setOnClickPendingIntent(R.id.img_cpu_graph, pendingIntent)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_FORCE_RESTART,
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
