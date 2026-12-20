package sk.gpswidget.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.PixelFormat
import android.net.TrafficStats
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.ProgressBar
import android.widget.RemoteViews
import android.widget.TextView
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.InputStreamReader
import java.util.LinkedList
import java.util.Locale
import kotlin.concurrent.thread

class SysMonitorService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    @Volatile
    private var isRunning = false
    private var workerThread: Thread? = null

    private var suProcess: Process? = null
    private var suOut: DataOutputStream? = null
    private var suIn: BufferedReader? = null

    private var windowManager: WindowManager? = null
    private var overlayView: View? = null

    private var prevIdle = 0L
    private var prevTotal = 0L
    private var prevRxBytes = 0L
    private var prevTxBytes = 0L
    private var prevTimeMs = 0L

    private val barIds = intArrayOf(
        R.id.bar_0, R.id.bar_1, R.id.bar_2, R.id.bar_3,
        R.id.bar_4, R.id.bar_5, R.id.bar_6, R.id.bar_7,
        R.id.bar_8, R.id.bar_9, R.id.bar_10, R.id.bar_11,
        R.id.bar_12, R.id.bar_13, R.id.bar_14, R.id.bar_15,
        R.id.bar_16, R.id.bar_17, R.id.bar_18, R.id.bar_19,
        R.id.bar_20, R.id.bar_21, R.id.bar_22, R.id.bar_23,
        R.id.bar_24, R.id.bar_25, R.id.bar_26, R.id.bar_27,
        R.id.bar_28, R.id.bar_29, R.id.bar_30
    )

    private val cpuHistory = LinkedList<Int>().apply { repeat(31) { add(2) } }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNotification()

        if (intent?.hasExtra("overlay") == true) {
            val enableOverlay = intent.getBooleanExtra("overlay", false)
            if (enableOverlay) showOverlayWindow() else removeOverlayWindow()
        }

        if (!isRunning || workerThread?.isAlive != true) {
            isRunning = true
            prevRxBytes = TrafficStats.getTotalRxBytes().coerceAtLeast(0L)
            prevTxBytes = TrafficStats.getTotalTxBytes().coerceAtLeast(0L)
            prevTimeMs = System.currentTimeMillis()
            startLoop()
        }
        return START_STICKY
    }

    private fun showOverlayWindow() {
        if (overlayView != null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) return

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        overlayView = LayoutInflater.from(this).inflate(R.layout.sys_widget_layout, null).apply {
            alpha = 0.85f
        }

        val layoutFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            480,
            165,
            layoutFlag,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            x = 24
            y = 24
        }

        windowManager?.addView(overlayView, params)
    }

    private fun removeOverlayWindow() {
        overlayView?.let {
            try { windowManager?.removeView(it) } catch (_: Exception) {}
        }
        overlayView = null
    }

    private fun startForegroundNotification() {
        val channelId = "sys_monitor_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "System Monitor", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        startForeground(
            102,
            builder.setContentTitle("System Monitor")
                .setSmallIcon(android.R.drawable.ic_menu_info_details)
                .build()
        )
    }

    private fun openSuShell(): Boolean {
        return try {
            closeSuShell()
            suProcess = Runtime.getRuntime().exec("su")
            suOut = DataOutputStream(suProcess!!.outputStream)
            suIn = BufferedReader(InputStreamReader(suProcess!!.inputStream))
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun closeSuShell() {
        try { suProcess?.destroy() } catch (_: Exception) {}
        try { suOut?.close() } catch (_: Exception) {}
        try { suIn?.close() } catch (_: Exception) {}
        suOut = null
        suIn = null
        suProcess = null
    }

    private fun startLoop() {
        workerThread = thread {
            var tick = 0
            val cmd = "head -n 1 /proc/stat; cat /sys/class/thermal/thermal_zone[0-3]/temp 2>/dev/null; echo ---END---\n"

            while (isRunning) {
                if (suProcess == null && !openSuShell()) {
                    try { Thread.sleep(2000L) } catch (_: Exception) {}
                    continue
                }

                try {
                    while (isRunning) {
                        val now = System.currentTimeMillis()

                        suOut?.writeBytes(cmd)
                        suOut?.flush()

                        var statLine = ""
                        var maxTempRaw = 0L

                        while (true) {
                            val line = suIn?.readLine() ?: throw IllegalStateException("SU EOF")
                            if (line == "---END---") break
                            if (line.startsWith("cpu ")) {
                                statLine = line
                            } else {
                                val t = line.trim().toLongOrNull() ?: 0L
                                val normalized = if (t > 1000) t / 1000 else t
                                if (normalized in 1..130 && normalized > maxTempRaw) {
                                    maxTempRaw = normalized
                                }
                            }
                        }

                        val cpuPct = calcCpu(statLine)
                        val tempC = maxTempRaw.toInt()

                        val rxNow = TrafficStats.getTotalRxBytes()
                        val txNow = TrafficStats.getTotalTxBytes()
                        val dtSec = ((now - prevTimeMs).coerceAtLeast(1L)) / 1000.0

                        val downBps = if (rxNow >= prevRxBytes && prevRxBytes > 0) {
                            ((rxNow - prevRxBytes) / dtSec).toLong()
                        } else 0L

                        val upBps = if (txNow >= prevTxBytes && prevTxBytes > 0) {
                            ((txNow - prevTxBytes) / dtSec).toLong()
                        } else 0L

                        if (rxNow >= 0) prevRxBytes = rxNow
                        if (txNow >= 0) prevTxBytes = txNow
                        prevTimeMs = now

                        cpuHistory.removeFirst()
                        cpuHistory.addLast(cpuPct.coerceIn(4, 100))
                        val snapshot = cpuHistory.toIntArray()

                        val fullUpdate = (tick % 40 == 0)

                        handler.post {
                            if (overlayView != null) {
                                updateOverlayView(cpuPct, tempC, downBps, upBps, snapshot)
                            }
                            updateAppWidget(cpuPct, tempC, downBps, upBps, snapshot, fullUpdate)
                        }

                        tick++
                        val sleepMs = (250L - (System.currentTimeMillis() - now)).coerceAtLeast(20L)
                        Thread.sleep(sleepMs)
                    }
                } catch (_: Exception) {
                    closeSuShell()
                    if (isRunning) {
                        try { Thread.sleep(1500L) } catch (_: Exception) {}
                    }
                }
            }
            closeSuShell()
        }
    }

    private fun calcCpu(line: String): Int {
        if (!line.startsWith("cpu ")) return 0
        val p = line.trim().split("\\s+".toRegex())
        if (p.size < 5) return 0
        val user = p[1].toLongOrNull() ?: 0L
        val nice = p[2].toLongOrNull() ?: 0L
        val sys = p[3].toLongOrNull() ?: 0L
        val idle = p[4].toLongOrNull() ?: 0L
        val iowait = p.getOrNull(5)?.toLongOrNull() ?: 0L
        val idleAll = idle + iowait
        val total = user + nice + sys + idleAll
        val dTotal = total - prevTotal
        val dIdle = idleAll - prevIdle
        prevTotal = total
        prevIdle = idleAll
        return if (dTotal <= 0) 0 else (((dTotal - dIdle) * 100.0 / dTotal).toInt()).coerceIn(0, 100)
    }

    private fun formatSpeed(bytesPerSec: Long): String {
        return when {
            bytesPerSec >= 1_048_576 -> String.format(Locale.US, "%.1f MB/s", bytesPerSec / 1_048_576.0)
            bytesPerSec >= 1024 -> "${bytesPerSec / 1024} KB/s"
            else -> "$bytesPerSec B/s"
        }
    }
    private fun updateOverlayView(cpu: Int, temp: Int, down: Long, up: Long, values: IntArray) {
        val tempText = if (temp > 0) "$temp °C" else "-- °C"
        val downText = "↓ ${formatSpeed(down)}"
        val upText = "↑ ${formatSpeed(up)}"

        overlayView?.let { v ->
            v.findViewById<TextView>(R.id.txt_cpu)?.text = "CPU $cpu%"
            v.findViewById<TextView>(R.id.txt_temp)?.text = tempText
            v.findViewById<TextView>(R.id.txt_down)?.text = downText
            v.findViewById<TextView>(R.id.txt_up)?.text = upText
            for (i in barIds.indices) {
                v.findViewById<ProgressBar>(barIds[i])?.progress = values[i]
            }
        }
    }

    private fun updateAppWidget(cpu: Int, temp: Int, down: Long, up: Long, values: IntArray, fullUpdate: Boolean) {
        val manager = AppWidgetManager.getInstance(this)
        val ids = manager.getAppWidgetIds(ComponentName(this, SysWidgetProvider::class.java))
        if (ids.isEmpty()) return

        val tempText = if (temp > 0) "$temp °C" else "-- °C"
        val downText = "↓ ${formatSpeed(down)}"
        val upText = "↑ ${formatSpeed(up)}"

        val views = RemoteViews(packageName, R.layout.sys_widget_layout)
        views.setTextViewText(R.id.txt_cpu, "CPU $cpu%")
        views.setTextViewText(R.id.txt_temp, tempText)
        views.setTextViewText(R.id.txt_down, downText)
        views.setTextViewText(R.id.txt_up, upText)

        for (i in barIds.indices) {
            views.setProgressBar(barIds[i], 100, values[i], false)
        }

        if (fullUpdate) {
            manager.updateAppWidget(ids, views)
        } else {
            manager.partiallyUpdateAppWidget(ids, views)
        }
    }

    override fun onDestroy() {
        isRunning = false
        removeOverlayWindow()
        closeSuShell()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
