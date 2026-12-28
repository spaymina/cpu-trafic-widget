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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenReceiver, filter)
        }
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

        closeSuShell()
        if (!isRunning || workerThread?.isAlive != true) {
            startWorker()
        }
    }

    private fun startWorker() {
        isRunning = true
        forceShellReset = false
        prevRxBytes = 0L
        prevTxBytes = 0L
        prevTimeMs = System.currentTimeMillis()
        startLoop()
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

        // Umožní plynulé presúvanie okna prstom po celej obrazovke
        view.setOnTouchListener(object : View.OnTouchListener {
            private var initialX = 0
            private var initialY = 0
            private var initialTouchX = 0f
            private var initialTouchY = 0f

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        // Pri prvom dotyku prepočítame súradnice na TOP|START, aby ťahanie fungovalo prirodzene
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
