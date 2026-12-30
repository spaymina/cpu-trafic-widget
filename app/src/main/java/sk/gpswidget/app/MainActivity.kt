package sk.gpswidget.app

import android.app.Activity
import android.os.Bundle
import android.widget.Toast
import kotlin.concurrent.thread

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        thread {
            val granted = try {
                val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
                p.waitFor() == 0
            } catch (_: Exception) {
                false
            }

            runOnUiThread {
                val msg = if (granted) {
                    "CPU Trafic Mon: Root povolený"
                } else {
                    "CPU Trafic Mon: Root zamietnutý"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                SysWidgetProvider.startMonitorService(this, forceReset = true)
                finish()
            }
        }
    }
}
