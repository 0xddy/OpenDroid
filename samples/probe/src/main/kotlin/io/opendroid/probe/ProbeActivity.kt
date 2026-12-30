package io.opendroid.probe

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File

/**
 * Minimal probe APK shared between host and guest container (R03 persistence baseline).
 */
class ProbeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val recordFile = File(filesDir, "probe_record.txt")

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 96, 48, 48)
        }
        val infoView = TextView(this)
        fun refresh() {
            val saved = if (recordFile.isFile) recordFile.readText() else "(暂无持久化记录)"
            infoView.text = buildString {
                appendLine("OpenDroid Probe (R03 持久化验证)")
                appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                appendLine("ABI: ${Build.SUPPORTED_ABIS.joinToString()}")
                appendLine("UID: ${android.os.Process.myUid()}")
                appendLine("持久化记录: $saved")
            }
        }
        val writeButton = Button(this).apply {
            text = "写入测试记录"
            setOnClickListener {
                recordFile.writeText("saved_at=${System.currentTimeMillis()} uid=${android.os.Process.myUid()}")
                refresh()
            }
        }

        refresh()
        layout.addView(infoView)
        layout.addView(writeButton)
        setContentView(layout)
    }
}
