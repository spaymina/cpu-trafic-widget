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
import android.graphics.RectF
import android.graphics.Shader
import android.net.TrafficStats
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.RemoteViews
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.InputStreamReader
import java.util.LinkedList
import java.util.Locale
import kotlin.concurrent.thread

class SysMonitorService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var isRunning = false
    private var suProcess: Process? = null
    private var suOut: DataOutputStream? = null
    private var suIn: BufferedReader? = null

    private var prevIdle = 0L
    private var prevTotal = 0L
    private var prevRxBytes = 0L
    private var prevTxBytes = 0L
    private var prevTimeMs = 0L

    // História posledných 24 hodnôt pre stĺpcový graf
    private val cpuHistory = LinkedList<Int>().apply { repeat(24) { add(0) } }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNotification()
        if (!isRunning) {
            isRunning = true
            prevRxBytes = TrafficStats.getTotalRxBytes()
            prevTxBytes = TrafficStats.getTotalTxBytes()
            prevTimeMs = System.currentTimeMillis()
            startLoop()
        }
        return START_STICKY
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
        startForeground(102, builder.setContentTitle("System Monitor").setSmallIcon(android.R.drawable.ic_menu_info_details).build())
    }

    private fun startLoop() {
        thread {
            try {
                suProcess = Runtime.getRuntime().exec("su")
                suOut = DataOutputStream(suProcess!!.outputStream)
                suIn = BufferedReader(InputStreamReader(suProcess!!.inputStream))

                while (isRunning) {
                    val now = System.currentTimeMillis()

                    // Prečítame CPU stat a teplotu čipu naraz
                    suOut?.writeBytes("head -n 1 /proc/stat; cat /sys/class/thermal/thermal_zone0/temp 2>/dev/null || echo 0\n")
                    suOut?.flush()

                    val statLine = suIn?.readLine() ?: ""
                    val tempRaw = suIn?.readLine()?.trim()?.toLongOrNull() ?: 0L

                    val cpuPct = calcCpu(statLine)
                    // Niektoré rádiá vracajú teplotu v tisícinách (napr. 54000), iné priamo (54)
                    val tempC = if (tempRaw > 1000) (tempRaw / 1000).toInt() else tempRaw.toInt()

                    // Výpočet rýchlosti siete (Download / Upload)
                    val rxNow = TrafficStats.getTotalRxBytes()
                    val txNow = TrafficStats.getTotalTxBytes()
                    val dtSec = ((now - prevTimeMs).coerceAtLeast(1L)) / 1000.0
                    val downBps = ((rxNow - prevRxBytes).coerceAtLeast(0L) / dtSec).toLong()
                    val upBps = ((txNow - prevTxBytes).coerceAtLeast(0L) / dtSec).toLong()

                    prevRxBytes = rxNow
                    prevTxBytes = txNow
                    prevTimeMs = now

                    // Posunieme históriu grafu
                    cpuHistory.removeFirst()
                    cpuHistory.addLast(cpuPct)
                    val graphBitmap = drawEqualizerBitmap(cpuHistory.toList())

                    handler.post {
                        updateWidget(cpuPct, tempC, downBps, upBps, graphBitmap)
                    }

                    val sleepMs = (250L - (System.currentTimeMillis() - now)).coerceAtLeast(20L)
                    Thread.sleep(sleepMs)
                }
            } catch (_: Exception) {
                isRunning = false
            }
        }
    }

    private fun drawEqualizerBitmap(values: List<Int>): Bitmap {
        val width = 360
        val height = 140
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        // Farebný prechod od modrej dole po tyrkysovú/červenú hore
        paint.shader = LinearGradient(
            0f, height.toFloat(), 0f, 0f,
            intArrayOf(Color.parseColor("#0284C7"), Color.parseColor("#38BDF8"), Color.parseColor("#F43F5E")),
            floatArrayOf(0f, 0.7f, 1f),
            Shader.TileMode.CLAMP
        )

        val count = values.size
        val gap = 4f
        val barWidth = (width - gap * (count - 1)) / count.toFloat()

        for (i in 0 until count) {
            val pct = values[i].coerceIn(2, 100) // min. 2% aby bolo vidieť spodnú linku
            val barHeight = (pct / 100f) * (height - 24f) // necháme hore miesto pre nápis CPU %
            val left = i * (barWidth + gap)
            val top = height - barHeight
            val right = left + barWidth
            val bottom = height.toFloat()

            canvas.drawRoundRect(RectF(left, top, right, bottom), 3f, 3f, paint)
        }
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

    private fun updateWidget(cpu: Int, temp: Int, down: Long, up: Long, bmp: Bitmap) {
        val manager = AppWidgetManager.getInstance(this)
        val ids = manager.getAppWidgetIds(ComponentName(this, SysWidgetProvider::class.java))
        if (ids.isEmpty()) return

        val views = RemoteViews(packageName, R.layout.sys_widget_layout)
        views.setTextViewText(R.id.txt_cpu, "CPU $cpu%")
        views.setTextViewText(R.id.txt_temp, if (temp > 0) "$temp °C" else "-- °C")
        views.setTextViewText(R.id.txt_down, "↓ ${formatSpeed(down)}")
        views.setTextViewText(R.id.txt_up, "↑ ${formatSpeed(up)}")
        views.setImageViewBitmap(R.id.img_cpu_graph, bmp)

        manager.partiallyUpdateAppWidget(ids, views)
    }

    override fun onDestroy() {
        isRunning = false
        try { suOut?.writeBytes("exit\n"); suProcess?.destroy() } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
