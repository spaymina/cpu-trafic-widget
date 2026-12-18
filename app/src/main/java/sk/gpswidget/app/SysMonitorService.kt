package sk.gpswidget.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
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
import android.widget.ImageView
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
        try { suProcess?.destroy() } catch (_: Exception) {}
        try { suOut?.close() } catch (_: Exception) {}
        try { suIn?.close() } catch (_: Exception) {}
        suOut = null
        suIn = null
        suProcess = null
    }

    private fun startLoop() {
        thread {
            var tick = 0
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
                        val snapshot = cpuHistory.toList()

                        if (overlayView != null) {
                            val ovBmp = drawEqualizerBitmap(snapshot, 360, 140)
                            handler.post {
                                updateOverlayView(cpuPct, tempC, downBps, upBps, ovBmp)
                            }
                        }

                        // Widget na ploche aktualizujeme každých 500 ms (2x za sekundu)
                        if (tick % 2 == 0) {
                            val wBmp = drawEqualizerBitmap(snapshot, 180, 70)
                            val fullUpdate = (tick % 20 == 0) // každých 5s plný refresh proti zatuhnutiu
                            handler.post {
                                updateAppWidget(cpuPct, tempC, downBps, upBps, wBmp, fullUpdate)
                            }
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
    private fun drawEqualizerBitmap(values: List<Int>, width: Int, height: Int): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        if (values.size < 2) return bmp

        val topPad = if (height >= 100) 26f else 14f
        val drawHeight = height - topPad
        val stepX = width.toFloat() / (values.size - 1)

        val linePath = android.graphics.Path()
        val fillPath = android.graphics.Path()

        for (i in values.indices) {
            val pct = values[i].coerceIn(1, 100)
            val x = i * stepX
            val y = height - (pct / 100f) * drawHeight

            if (i == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, height.toFloat())
                fillPath.lineTo(x, y)
            } else {
                linePath.lineTo(x, y)
                fillPath.lineTo(x, y)
            }
            if (i == values.size - 1) {
                fillPath.lineTo(x, height.toFloat())
                fillPath.close()
            }
        }

        // 1. Jemný priesvitný tieň pod vláskom
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            shader = LinearGradient(
                0f, topPad, 0f, height.toFloat(),
                intArrayOf(Color.parseColor("#4438BDF8"), Color.TRANSPARENT),
                null,
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawPath(fillPath, fillPaint)

        // 2. Samotný tenučký vlások (1.5 px)
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = if (width >= 300) 2.2f else 1.4f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            shader = LinearGradient(
                0f, height.toFloat(), 0f, topPad,
                intArrayOf(Color.parseColor("#0284C7"), Color.parseColor("#38BDF8"), Color.parseColor("#F43F5E")),
                floatArrayOf(0f, 0.7f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawPath(linePath, linePaint)

        return bmp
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

    private fun updateOverlayView(cpu: Int, temp: Int, down: Long, up: Long, bmp: Bitmap) {
        val tempText = if (temp > 0) "$temp °C" else "-- °C"
        val downText = "↓ ${formatSpeed(down)}"
        val upText = "↑ ${formatSpeed(up)}"

        overlayView?.let { v ->
            v.findViewById<TextView>(R.id.txt_cpu)?.text = "CPU $cpu%"
            v.findViewById<TextView>(R.id.txt_temp)?.text = tempText
            v.findViewById<TextView>(R.id.txt_down)?.text = downText
            v.findViewById<TextView>(R.id.txt_up)?.text = upText
            v.findViewById<ImageView>(R.id.img_cpu_graph)?.setImageBitmap(bmp)
        }
    }

    private fun updateAppWidget(cpu: Int, temp: Int, down: Long, up: Long, bmp: Bitmap, fullUpdate: Boolean) {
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
        views.setImageViewBitmap(R.id.img_cpu_graph, bmp)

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
