package io.opendroid.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.opendroid.app.ui.OpenDroidRoot
import java.io.File

class MainActivity : ComponentActivity() {
    private val vm: OpenDroidViewModel by viewModels()
    private var initialDisplayInstanceId by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleDebugLaunchIntent(intent)
        setContent {
            OpenDroidRoot(
                vm = vm,
                initialDisplayInstanceId = initialDisplayInstanceId,
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleDebugLaunchIntent(intent)
    }

    private fun handleDebugLaunchIntent(intent: Intent?) {
        if (!BuildConfig.DEBUG || intent == null) return
        val startExistingId = intent.getStringExtra(EXTRA_DEBUG_START_INSTANCE)
        if (!startExistingId.isNullOrBlank()) {
            vm.startInstance(startExistingId)
            initialDisplayInstanceId = startExistingId
            return
        }
        val vromPath = intent.getStringExtra(EXTRA_DEBUG_IMPORT_VROM)
        val autoStart = intent.getBooleanExtra(EXTRA_DEBUG_AUTO_START, false)
        if (!vromPath.isNullOrBlank()) {
            val file = File(vromPath)
            if (file.isFile) {
                vm.importLocalVrom(file, autoStart = autoStart) { createdId ->
                    initialDisplayInstanceId = createdId
                }
            }
        }
    }

    companion object {
        const val EXTRA_DEBUG_IMPORT_VROM = "debug_import_vrom"
        const val EXTRA_DEBUG_AUTO_START = "debug_auto_start"
        const val EXTRA_DEBUG_START_INSTANCE = "debug_start_instance"
    }
}
