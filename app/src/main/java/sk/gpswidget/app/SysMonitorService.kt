package sk.gpswidget.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.net.TrafficStats
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.Spannable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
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

    private val cpuHistory = LinkedList<Int>().apply { repeat(24) { add(0) } }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNotification()

        if (intent?.hasExtra("overlay") == true) {
            val enableOverlay = intent.getBooleanExtra("overlay", false)
            if (enableOverlay) showOverlayWindow() else removeOverlayWindow()
        }

        if (!isRunning) {
            isRunning = true
            prevRxBytes = TrafficStats.getTotalRxBytes()
            prevTxBytes = TrafficStats.getTotalTxBytes()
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
        try {
            suOut?.writeBytes("exit\n")
            suOut?.flush()
            suProcess?.destroy()
        } catch (_: Exception) {}
        suOut = null
        suIn = null
        suProcess = null
    }

    private fun startLoop() {
        thread {
            while (isRunning) {
                if (suProcess == null && !openSuShell()) {
                    try { Thread.sleep(2000L) } catch (_: Exception) {}
                    continue
                }

                try {
                    while (isRunning) {
                        val now = System.currentTimeMillis()

                        suOut?.writeBytes("head -n 1 /proc/stat; cat /sys/class/thermal/thermal_zone0/temp 2>/dev/null || echo 0\n")
                        suOut?.flush()

                        val statLine = suIn?.readLine() ?: throw IllegalStateException("SU EOF")
                        val tempRaw = suIn?.readLine()?.trim()?.toLongOrNull() ?: 0L

                        val cpuPct = calcCpu(statLine)
                        val tempC = if (tempRaw > 1000) (tempRaw / 1000).toInt() else tempRaw.toInt()

                        val rxNow = TrafficStats.getTotalRxBytes()
                        val txNow = TrafficStats.getTotalTxBytes()
                        val dtSec = ((now - prevTimeMs).coerceAtLeast(1L)) / 1000.0
                        val downBps = ((rxNow - prevRxBytes).coerceAtLeast(0L) / dtSec).toLong()
                        val upBps = ((txNow - prevTxBytes).coerceAtLeast(0L) / dtSec).toLong()

                        prevRxBytes = rxNow
                        prevTxBytes = txNow
                        prevTimeMs = now

                        cpuHistory.removeFirst()
                        cpuHistory.addLast(cpuPct)
                        val eqText = buildEqualizerText(cpuHistory.toList())

                        handler.post {
                            updateViews(cpuPct, tempC, downBps, upBps, eqText)
                        }

                        val sleepMs = (250L - (System.currentTimeMillis() - now)).coerceAtLeast(20L)
                        Thread.sleep(sleepMs)
                    }
                } catch (_: Exception) {
                    closeSuShell()
                    if (isRunning) {
                        try { Thread.sleep(2000L) } catch (_: Exception) {}
                    }
                }
            }
            closeSuShell()
        }
    }
    private fun buildEqualizerText(values: List<Int>): SpannableString {
        val rows = 8
        val sb = StringBuilder()

        for (row in (rows - 1) downTo 0) {
            for (i in values.indices) {
                sb.append(":")
            }
            if (row > 0) sb.append("\n")
        }

        val spannable = SpannableString(sb.toString())
        val cols = values.size
        val lineLength = cols + 1

        val colorOff = Color.parseColor("#25FFFFFF")
        val colorLow = Color.parseColor("#0284C7")
        val colorMid = Color.parseColor("#38BDF8")
        val colorHigh = Color.parseColor("#F43F5E")

        for (row in (rows - 1) downTo 0) {
            val visualRow = (rows - 1) - row
            val threshold = ((row + 1) * 100) / rows

            val rowColor = when {
                row >= rows - 2 -> colorHigh
                row >= rows / 2 -> colorMid
                else -> colorLow
            }

            for (col in 0 until cols) {
                val idx = visualRow * lineLength + col
                val isLit = values[col] >= threshold || (row == 0 && values[col] > 0)
                spannable.setSpan(
                    ForegroundColorSpan(if (isLit) rowColor else colorOff),
                    idx,
                    idx + 1,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
        return spannable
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

    private fun updateViews(cpu: Int, temp: Int, down: Long, up: Long, eqText: SpannableString) {
        val tempText = if (temp > 0) "$temp °C" else "-- °C"
        val downText = "↓ ${formatSpeed(down)}"
        val upText = "↑ ${formatSpeed(up)}"

        overlayView?.let { v ->
            v.findViewById<TextView>(R.id.txt_cpu)?.text = "CPU $cpu%"
            v.findViewById<TextView>(R.id.txt_temp)?.text = tempText
            v.findViewById<TextView>(R.id.txt_down)?.text = downText
            v.findViewById<TextView>(R.id.txt_up)?.text = upText
            v.findViewById<TextView>(R.id.txt_cpu_graph)?.text = eqText
        }

        val manager = AppWidgetManager.getInstance(this)
        val ids = manager.getAppWidgetIds(ComponentName(this, SysWidgetProvider::class.java))
        if (ids.isNotEmpty()) {
            val views = RemoteViews(packageName, R.layout.sys_widget_layout)
            views.setTextViewText(R.id.txt_cpu, "CPU $cpu%")
            views.setTextViewText(R.id.txt_temp, tempText)
            views.setTextViewText(R.id.txt_down, downText)
            views.setTextViewText(R.id.txt_up, upText)
            views.setTextViewText(R.id.txt_cpu_graph, eqText)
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
