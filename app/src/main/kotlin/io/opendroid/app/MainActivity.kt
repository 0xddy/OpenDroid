package io.opendroid.app

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.opendroid.app.ui.DisplayOpenRequest
import io.opendroid.app.ui.GuestKeyRouter
import io.opendroid.app.ui.OpenDroidRoot
import io.opendroid.permission.HardwareSharePolicy
import java.io.File

class MainActivity : ComponentActivity() {
    private val vm: OpenDroidViewModel by viewModels()
    private var openDisplayRequest by mutableStateOf<DisplayOpenRequest?>(null)
    private var requestNonce = 0L

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        GuestKeyRouter.handler?.invoke(event) == true || super.dispatchKeyEvent(event)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        handleLaunchIntent(intent)
        setContent {
            OpenDroidRoot(
                vm = vm,
                openDisplayRequest = openDisplayRequest,
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        vm.onHostForegrounded()
    }

    override fun onResume() {
        super.onResume()
        vm.recheckHostSetup()
    }

    override fun onStop() {
        super.onStop()
        // PRD §3 / DEV §4: Leaving foreground pauses host hardware acquisition and waits for user resume.
        if (!isChangingConfigurations) {
            vm.onHostBackgrounded()
        }
    }

    private fun requestOpenDisplay(instanceId: String) {
        openDisplayRequest = DisplayOpenRequest(instanceId = instanceId, nonce = ++requestNonce)
    }

    private fun handleLaunchIntent(intent: Intent?) {
        if (intent == null) return

        val openInstanceId = intent.getStringExtra(EXTRA_OPEN_INSTANCE_ID)
        if (!openInstanceId.isNullOrBlank()) {
            requestOpenDisplay(openInstanceId)
            return
        }

        handleDebugLaunchIntent(intent)
    }

    private fun handleDebugLaunchIntent(intent: Intent) {
        if (!BuildConfig.DEBUG) return

        val hwInstanceId = intent.getStringExtra(EXTRA_DEBUG_HW_INSTANCE)
        val hwChannels = intent.getStringExtra(EXTRA_DEBUG_HW_CHANNELS)
        if (!hwInstanceId.isNullOrBlank() && hwChannels != null) {
            val tokens = hwChannels.split(',').map { it.trim().lowercase() }.toSet()
            vm.updateHardwareShares(
                hwInstanceId,
                HardwareSharePolicy(
                    location = "location" in tokens,
                    motionSensors = "sensors" in tokens || "motion" in tokens,
                    camera = "camera" in tokens,
                    microphone = "mic" in tokens || "microphone" in tokens,
                ),
            )
            return
        }

        val installInstanceId = intent.getStringExtra(EXTRA_DEBUG_INSTALL_INSTANCE)
        val apkPath = intent.getStringExtra(EXTRA_DEBUG_INSTALL_APK)
        val launchAfter = intent.getBooleanExtra(EXTRA_DEBUG_LAUNCH_AFTER_INSTALL, false)
        if (!installInstanceId.isNullOrBlank() && !apkPath.isNullOrBlank()) {
            val file = File(apkPath)
            if (file.isFile) {
                vm.installLocalApk(installInstanceId, file, launchAfterInstall = launchAfter) {
                    requestOpenDisplay(installInstanceId)
                }
            }
            return
        }

        val startExistingId = intent.getStringExtra(EXTRA_DEBUG_START_INSTANCE)
        if (!startExistingId.isNullOrBlank()) {
            vm.startInstance(startExistingId)
            requestOpenDisplay(startExistingId)
            return
        }

        val vromPath = intent.getStringExtra(EXTRA_DEBUG_IMPORT_VROM)
        val autoStart = intent.getBooleanExtra(EXTRA_DEBUG_AUTO_START, false)
        if (!vromPath.isNullOrBlank()) {
            val file = File(vromPath)
            if (file.isFile) {
                vm.importLocalVrom(file, autoStart = autoStart) { createdId ->
                    requestOpenDisplay(createdId)
                }
            }
        }
    }

    companion object {
        const val EXTRA_OPEN_INSTANCE_ID = "open_instance_id"
        const val EXTRA_DEBUG_IMPORT_VROM = "debug_import_vrom"
        const val EXTRA_DEBUG_AUTO_START = "debug_auto_start"
        const val EXTRA_DEBUG_START_INSTANCE = "debug_start_instance"
        const val EXTRA_DEBUG_INSTALL_INSTANCE = "debug_install_instance"
        const val EXTRA_DEBUG_INSTALL_APK = "debug_install_apk"
        const val EXTRA_DEBUG_LAUNCH_AFTER_INSTALL = "debug_launch_after_install"
        const val EXTRA_DEBUG_HW_INSTANCE = "debug_hw_instance"
        const val EXTRA_DEBUG_HW_CHANNELS = "debug_hw_channels"
    }
}
