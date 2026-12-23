package sk.gpswidget.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.Shader
import android.net.TrafficStats
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.RemoteViews
import android.widget.TextView
import android.widget.Toast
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
    @Volatile
    private var forceShellReset = false
    @Volatile
    private var forceFullUpdate = false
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

    private val historySize = 28
    private val cpuHistory = LinkedList<Int>().apply { repeat(historySize) { add(2) } }

    private val widgetBitmap = Bitmap.createBitmap(600, 200, Bitmap.Config.ARGB_8888)
    private val widgetCanvas = Canvas(widgetBitmap)
    private val graphPath = Path()
    private val fillPath = Path()

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        shader = LinearGradient(
            0f, 200f, 0f, 0f,
            intArrayOf(Color.parseColor("#0284C7"), Color.parseColor("#38BDF8"), Color.parseColor("#F43F5E")),
            floatArrayOf(0f, 0.7f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        shader = LinearGradient(
            0f, 0f, 0f, 200f,
            intArrayOf(Color.parseColor("#5538BDF8"), Color.parseColor("#000284C7")),
            null,
            Shader.TileMode.CLAMP
        )
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_ON || intent?.action == Intent.ACTION_USER_PRESENT) {
                resetShellAndRestartLoop()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        registerReceiver(screenReceiver, filter)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNotification()

        if (intent?.hasExtra("overlay") == true) {
            val enableOverlay = intent.getBooleanExtra("overlay", false)
            if (enableOverlay) showOverlayWindow() else removeOverlayWindow()
        }

        val isForceReset = intent?.getBooleanExtra("force_reset", false) == true
        if (isForceReset) {
            Toast.makeText(this, "Obnovujem CPU monitor...", Toast.LENGTH_SHORT).show()
            resetShellAndRestartLoop()
        } else if (!isRunning || workerThread?.isAlive != true) {
            startWorker()
        }

        return START_STICKY
    }

    private fun resetShellAndRestartLoop() {
        forceShellReset = true
        forceFullUpdate = true

        synchronized(cpuHistory) {
            cpuHistory.clear()
            repeat(historySize) { cpuHistory.add(2) }
        }
        prevTotal = 0L
        prevIdle = 0L
        prevRxBytes = TrafficStats.getTotalRxBytes().coerceAtLeast(0L)
        prevTxBytes = TrafficStats.getTotalTxBytes().coerceAtLeast(0L)
        prevTimeMs = System.currentTimeMillis()

        closeSuShell()
        if (!isRunning || workerThread?.isAlive != true) {
            startWorker()
        }
    }

    private fun startWorker() {
        isRunning = true
        forceShellReset = false
        prevRxBytes = TrafficStats.getTotalRxBytes().coerceAtLeast(0L)
        prevTxBytes = TrafficStats.getTotalTxBytes().coerceAtLeast(0L)
        prevTimeMs = System.currentTimeMillis()
        startLoop()
    }

    private fun isScreenOn(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isInteractive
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
        try { suOut?.close() } catch (_: Exception) {}
        try { suIn?.close() } catch (_: Exception) {}
        try { suProcess?.destroyForcibly() } catch (_: Exception) {}
        suOut = null
        suIn = null
        suProcess = null
    }
    private fun startLoop() {
        workerThread = thread {
            var tick = 0
            val cmd = "head -n 1 /proc/stat; cat /sys/class/thermal/thermal_zone[0-3]/temp 2>/dev/null; echo ---END---\n"

            while (isRunning) {
                if (!isScreenOn()) {
                    try { Thread.sleep(1000L) } catch (_: Exception) {}
                    continue
                }

                if (forceShellReset || suProcess == null) {
                    forceShellReset = false
                    if (!openSuShell()) {
                        try { Thread.sleep(2000L) } catch (_: Exception) {}
                        continue
                    }
                }

                try {
                    while (isRunning && !forceShellReset && isScreenOn()) {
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

                        val snapshot = synchronized(cpuHistory) {
                            cpuHistory.removeFirst()
                            cpuHistory.addLast(cpuPct)
                            cpuHistory.toList()
                        }

                        val fullUpdate = (tick % 40 == 0) || forceFullUpdate
                        if (forceFullUpdate) forceFullUpdate = false

                        handler.post {
                            renderRibbonToReusableBitmap(snapshot)
                            if (overlayView != null) {
                                updateOverlayView(cpuPct, tempC, downBps, upBps)
                            }
                            updateAppWidget(cpuPct, tempC, downBps, upBps, fullUpdate)
                        }

                        tick++
                        val sleepMs = (250L - (System.currentTimeMillis() - now)).coerceAtLeast(20L)
                        Thread.sleep(sleepMs)
                    }
                } catch (_: Exception) {
                    closeSuShell()
                    if (isRunning) {
                        try { Thread.sleep(1000L) } catch (_: Exception) {}
                    }
                }
            }
            closeSuShell()
        }
    }

    private fun renderRibbonToReusableBitmap(values: List<Int>) {
        widgetCanvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        if (values.size < 2) return

        val width = widgetBitmap.width.toFloat()
        val height = widgetBitmap.height.toFloat()
        val topPad = 28f
        val bottomPad = 6f
        val usableHeight = height - topPad - bottomPad
        val stepX = width / (values.size - 1)

        graphPath.reset()
        fillPath.reset()

        fun getY(index: Int): Float {
            val pct = values[index].coerceIn(0, 100)
            return (height - bottomPad) - (pct / 100f) * usableHeight
        }

        var prevX = 0f
        var prevY = getY(0)
        graphPath.moveTo(prevX, prevY)
        fillPath.moveTo(0f, height)
        fillPath.lineTo(prevX, prevY)

        for (i in 1 until values.size) {
            val currX = i * stepX
            val currY = getY(i)
            val midX = (prevX + currX) / 2f
            graphPath.cubicTo(midX, prevY, midX, currY, currX, currY)
            fillPath.cubicTo(midX, prevY, midX, currY, currX, currY)
            prevX = currX
            prevY = currY
        }

        fillPath.lineTo(width, height)
        fillPath.close()

        widgetCanvas.drawPath(fillPath, fillPaint)
        widgetCanvas.drawPath(graphPath, linePaint)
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

    private fun updateOverlayView(cpu: Int, temp: Int, down: Long, up: Long) {
        val tempText = if (temp > 0) "$temp °C" else "-- °C"
        val downText = "↓ ${formatSpeed(down)}"
        val upText = "↑ ${formatSpeed(up)}"

        overlayView?.let { v ->
            v.findViewById<TextView>(R.id.txt_cpu)?.text = "CPU $cpu%"
            v.findViewById<TextView>(R.id.txt_temp)?.text = tempText
            v.findViewById<TextView>(R.id.txt_down)?.text = downText
            v.findViewById<TextView>(R.id.txt_up)?.text = upText
            v.findViewById<ImageView>(R.id.img_cpu_graph)?.setImageBitmap(widgetBitmap)
        }
    }

    private fun updateAppWidget(cpu: Int, temp: Int, down: Long, up: Long, fullUpdate: Boolean) {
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
        views.setImageViewBitmap(R.id.img_cpu_graph, widgetBitmap)

        if (fullUpdate) {
            SysWidgetProvider.attachClickRefresh(this, views)
            manager.updateAppWidget(ids, views)
        } else {
            manager.partiallyUpdateAppWidget(ids, views)
        }
    }

    override fun onDestroy() {
        isRunning = false
        try { unregisterReceiver(screenReceiver) } catch (_: Exception) {}
        removeOverlayWindow()
        closeSuShell()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
