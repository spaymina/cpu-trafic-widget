package sk.gpswidget.app

import android.annotation.SuppressLint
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
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.Shader
import android.graphics.Typeface
import android.net.TrafficStats
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.Spannable
import android.text.SpannableString
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.RemoteViews
import android.widget.TextView
import android.widget.Toast
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.File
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
    @Volatile
    private var lastTickMs = 0L
    @Volatile
    private var workerGen = 0

    private var suProcess: Process? = null
    private var suOut: DataOutputStream? = null
    private var suIn: BufferedReader? = null

    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var overlayParams: WindowManager.LayoutParams? = null

    private var prevIdle = 0L
    private var prevTotal = 0L
    private var prevRxBytes = 0L
    private var prevTxBytes = 0L
    private var prevTimeMs = 0L

    private var dispDownBps = 0L
    private var dispUpBps = 0L
    private var downHoldTicks = 0
    private var upHoldTicks = 0
    private var dispCpuPct = 0
    private var dispTempC = 0

    private val historySize = 28
    private val cpuHistory = LinkedList<Int>().apply { repeat(historySize) { add(2) } }

    private val widgetBitmap = Bitmap.createBitmap(600, 200, Bitmap.Config.ARGB_8888)
    private val widgetCanvas = Canvas(widgetBitmap)
    private val graphPath = Path()
    private val fillPath = Path()

    private val verticalCpuBitmap: Bitmap by lazy {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#94A3B8")
            textSize = 36f
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            letterSpacing = 0.25f
        }
        val text = "CPU"
        val textWidth = p.measureText(text).toInt().coerceAtLeast(10)
        val fm = p.fontMetrics
        val textHeight = (fm.descent - fm.ascent).toInt().coerceAtLeast(10)

        // Po otočení o -90° sa šírka textu stane výškou obrázka a výška textu šírkou obrázka
        val bmp = Bitmap.createBitmap(textHeight, textWidth, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.save()
        c.translate(0f, textWidth.toFloat())
        c.rotate(-90f)
        c.drawText(text, 0f, -fm.ascent, p)
        c.restore()
        bmp
    }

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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenReceiver, filter)
        }

        handler.postDelayed(object : Runnable {
            override fun run() {
                if (isRunning && isScreenOn() && lastTickMs > 0L) {
                    val stuckMs = System.currentTimeMillis() - lastTickMs
                    if (stuckMs > 3500L) {
                        resetShellAndRestartLoop()
                    }
                }
                handler.postDelayed(this, 3000L)
            }
        }, 3000L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNotification()

        if (intent?.hasExtra("overlay") == true) {
            val enableOverlay = intent.getBooleanExtra("overlay", false)
            if (enableOverlay) {
                val pos = intent.getStringExtra("pos") ?: "bottom_left"
                val customX = intent.getIntExtra("x", 24)
                val customY = intent.getIntExtra("y", 24)
                showOverlayWindow(pos, customX, customY)
            } else {
                removeOverlayWindow()
            }
        } else if (intent?.hasExtra("pos") == true && overlayView != null) {
            val pos = intent.getStringExtra("pos") ?: "bottom_left"
            val customX = intent.getIntExtra("x", 24)
            val customY = intent.getIntExtra("y", 24)
            updateOverlayPosition(pos, customX, customY)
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
        prevRxBytes = 0L
        prevTxBytes = 0L
        prevTimeMs = System.currentTimeMillis()
        lastTickMs = System.currentTimeMillis()

        val oldThread = workerThread
        workerThread = null
        closeSuShell()
        try { oldThread?.interrupt() } catch (_: Exception) {}

        startWorker()
    }

    private fun startWorker() {
        workerGen++
        isRunning = true
        forceShellReset = false
        prevRxBytes = 0L
        prevTxBytes = 0L
        prevTimeMs = System.currentTimeMillis()
        lastTickMs = System.currentTimeMillis()
        startLoop(workerGen)
    }

    private fun isScreenOn(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isInteractive
    }

    private fun resolveGravity(pos: String): Int {
        return when (pos.lowercase(Locale.ROOT)) {
            "top_right", "tr" -> Gravity.TOP or Gravity.END
            "top_left", "tl" -> Gravity.TOP or Gravity.START
            "bottom_right", "br" -> Gravity.BOTTOM or Gravity.END
            else -> Gravity.BOTTOM or Gravity.START
        }
    }

    private fun updateOverlayPosition(pos: String, customX: Int, customY: Int) {
        val view = overlayView ?: return
        val params = overlayParams ?: return
        params.gravity = resolveGravity(pos)
        params.x = customX
        params.y = customY
        try {
            windowManager?.updateViewLayout(view, params)
        } catch (_: Exception) {}
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showOverlayWindow(pos: String = "bottom_left", customX: Int = 24, customY: Int = 24) {
        if (overlayView != null) {
            updateOverlayPosition(pos, customX, customY)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) return

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val view = LayoutInflater.from(this).inflate(R.layout.sys_widget_layout, null).apply {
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
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = resolveGravity(pos)
            x = customX
            y = customY
        }

        view.setOnTouchListener(object : View.OnTouchListener {
            private var initialX = 0
            private var initialY = 0
            private var initialTouchX = 0f
            private var initialTouchY = 0f

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        if (params.gravity != (Gravity.TOP or Gravity.START)) {
                            val loc = IntArray(2)
                            v.getLocationOnScreen(loc)
                            params.gravity = Gravity.TOP or Gravity.START
                            params.x = loc[0]
                            params.y = loc[1]
                            try { windowManager?.updateViewLayout(v, params) } catch (_: Exception) {}
                        }
                        initialX = params.x
                        initialY = params.y
                        initialTouchX = event.rawX
                        initialTouchY = event.rawY
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params.x = initialX + (event.rawX - initialTouchX).toInt()
                        params.y = initialY + (event.rawY - initialTouchY).toInt()
                        try { windowManager?.updateViewLayout(v, params) } catch (_: Exception) {}
                        return true
                    }
                }
                return false
            }
        })

        overlayView = view
        overlayParams = params
        windowManager?.addView(view, params)
    }
    private fun removeOverlayWindow() {
        overlayView?.let {
            try { windowManager?.removeView(it) } catch (_: Exception) {}
        }
        overlayView = null
        overlayParams = null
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
        val notification = builder.setContentTitle("System Monitor")
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                102,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(102, notification)
        }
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

    private fun parseProcNetLine(line: String, acc: LongArray) {
        val colonIdx = line.indexOf(':')
        if (colonIdx <= 0) return
        val iface = line.substring(0, colonIdx).trim()
        if (iface == "lo" || iface.startsWith("dummy") || iface.startsWith("sit") || iface.startsWith("ip6tnl")) return
        val nums = line.substring(colonIdx + 1).trim().split("\\s+".toRegex())
        if (nums.size >= 9) {
            acc[0] += nums[0].toLongOrNull() ?: 0L
            acc[1] += nums[8].toLongOrNull() ?: 0L
        }
    }

    private fun readLocalNetFallback(): Pair<Long, Long> {
        val acc = longArrayOf(0L, 0L)
        try {
            File("/proc/net/dev").forEachLine { parseProcNetLine(it, acc) }
        } catch (_: Exception) {}
        if (acc[0] == 0L && acc[1] == 0L) {
            val rx = TrafficStats.getTotalRxBytes()
            val tx = TrafficStats.getTotalTxBytes()
            if (rx > 0) acc[0] = rx
            if (tx > 0) acc[1] = tx
        }
        return Pair(acc[0], acc[1])
    }

    private fun startLoop(myGen: Int) {
        workerThread = thread {
            var tick = 0
            val cmd = "head -n 1 /proc/stat; cat /sys/class/thermal/thermal_zone[0-3]/temp 2>/dev/null; echo ---NET---; cat /proc/net/dev 2>/dev/null; echo ---END---\n"

            while (isRunning && myGen == workerGen) {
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
                    while (isRunning && !forceShellReset && isScreenOn() && myGen == workerGen) {
                        val now = System.currentTimeMillis()

                        suOut?.writeBytes(cmd)
                        suOut?.flush()

                        var statLine = ""
                        var maxTempRaw = 0L
                        var readingNet = false
                        val netAcc = longArrayOf(0L, 0L)

                        while (true) {
                            val line = suIn?.readLine() ?: throw IllegalStateException("SU EOF")
                            if (line == "---END---") break
                            if (line == "---NET---") {
                                readingNet = true
                                continue
                            }
                            if (!readingNet) {
                                if (line.startsWith("cpu ")) {
                                    statLine = line
                                } else {
                                    val t = line.trim().toLongOrNull() ?: 0L
                                    val normalized = if (t > 1000) t / 1000 else t
                                    if (normalized in 1..130 && normalized > maxTempRaw) {
                                        maxTempRaw = normalized
                                    }
                                }
                            } else {
                                parseProcNetLine(line, netAcc)
                            }
                        }

                        val cpuPct = calcCpu(statLine)
                        val tempC = maxTempRaw.toInt()
                        if (tick % 4 == 0) {
                            dispCpuPct = cpuPct
                            dispTempC = tempC
                        }

                        var rxNow = netAcc[0]
                        var txNow = netAcc[1]
                        if (rxNow == 0L && txNow == 0L) {
                            val fb = readLocalNetFallback()
                            rxNow = fb.first
                            txNow = fb.second
                        }

                        val dtSec = ((now - prevTimeMs).coerceAtLeast(1L)) / 1000.0

                        val rawDownBps = if (rxNow >= prevRxBytes && prevRxBytes > 0) {
                            ((rxNow - prevRxBytes) / dtSec).toLong()
                        } else 0L

                        val rawUpBps = if (txNow >= prevTxBytes && prevTxBytes > 0) {
                            ((txNow - prevTxBytes) / dtSec).toLong()
                        } else 0L

                        if (rawDownBps >= dispDownBps) {
                            dispDownBps = rawDownBps
                            downHoldTicks = 4
                        } else if (downHoldTicks > 0) {
                            downHoldTicks--
                        } else {
                            dispDownBps = rawDownBps
                        }

                        if (rawUpBps >= dispUpBps) {
                            dispUpBps = rawUpBps
                            upHoldTicks = 4
                        } else if (upHoldTicks > 0) {
                            upHoldTicks--
                        } else {
                            dispUpBps = rawUpBps
                        }

                        val downBps = dispDownBps
                        val upBps = dispUpBps

                        if (rxNow > 0) prevRxBytes = rxNow
                        if (txNow > 0) prevTxBytes = txNow
                        prevTimeMs = now

                        val snapshot = synchronized(cpuHistory) {
                            cpuHistory.removeFirst()
                            cpuHistory.addLast(cpuPct)
                            cpuHistory.toList()
                        }

                        val fullUpdate = (tick % 40 == 0) || forceFullUpdate
                        if (forceFullUpdate) forceFullUpdate = false

                        lastTickMs = System.currentTimeMillis()

                        handler.post {
                            renderRibbonToReusableBitmap(snapshot)
                            if (overlayView != null) {
                                updateOverlayView(dispCpuPct, dispTempC, downBps, upBps)
                            }
                            updateAppWidget(dispCpuPct, dispTempC, downBps, upBps, fullUpdate)
                        }

                        tick++
                        val sleepMs = (250L - (System.currentTimeMillis() - now)).coerceAtLeast(20L)
                        Thread.sleep(sleepMs)
                    }
                } catch (_: Exception) {
                    if (myGen == workerGen) closeSuShell()
                    if (isRunning && myGen == workerGen) {
                        try { Thread.sleep(1000L) } catch (_: Exception) {}
                    }
                }
            }
            if (myGen == workerGen) closeSuShell()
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

    private fun formatStyledSpeed(arrow: String, bytesPerSec: Long): CharSequence {
        val (numStr, unitStr) = when {
            bytesPerSec >= 1_048_576 -> Pair(String.format(Locale.US, "%.1f", bytesPerSec / 1_048_576.0), "MB/s")
            bytesPerSec >= 1024 -> Pair("${bytesPerSec / 1024}", "KB/s")
            else -> Pair("$bytesPerSec", "B/s")
        }
        val full = "$arrow $numStr $unitStr"
        return SpannableString(full).apply {
            setSpan(RelativeSizeSpan(0.60f), 0, arrow.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            val unitStart = full.length - unitStr.length
            setSpan(RelativeSizeSpan(0.55f), unitStart, full.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun updateOverlayView(cpu: Int, temp: Int, down: Long, up: Long) {
        val cpuText = if (cpu < 10) "\u2007$cpu%" else "$cpu%"
        val tempText = if (temp > 0) "$temp °C" else "-- °C"
        val downText = formatStyledSpeed("↓", down)
        val upText = formatStyledSpeed("↑", up)

        overlayView?.let { v ->
            v.findViewById<TextView>(R.id.txt_cpu)?.text = cpuText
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

        val cpuText = if (cpu < 10) "\u2007$cpu%" else "$cpu%"
        val tempText = if (temp > 0) "$temp °C" else "-- °C"
        val downText = formatStyledSpeed("↓", down)
        val upText = formatStyledSpeed("↑", up)

        val views = RemoteViews(packageName, R.layout.sys_widget_layout)
        views.setTextViewText(R.id.txt_cpu, cpuText)
        views.setTextViewText(R.id.txt_temp, tempText)
        views.setTextViewText(R.id.txt_down, downText)
        views.setTextViewText(R.id.txt_up, upText)
        views.setImageViewBitmap(R.id.img_cpu_graph, widgetBitmap)

        SysWidgetProvider.attachClickRefresh(this, views)
        if (fullUpdate) {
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
