package io.opendroid.app.state

import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import io.opendroid.app.HostLaunchCheck
import io.opendroid.app.OpenDroidApplication
import io.opendroid.app.checkLaunch
import io.opendroid.app.computeRecommendedDisplaySize
import io.opendroid.app.readProcessLimit
import io.opendroid.app.wireless.WirelessSetup
import io.opendroid.instance.InstanceController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coordinates pre-launch host readiness checks (phantom process limit & kernel info),
 * wireless ADB setup prompts, and host-matched guest display dimension calculation.
 */
internal class HostLaunchCoordinator(
    private val app: OpenDroidApplication,
    private val controller: InstanceController,
    private val uiScope: CoroutineScope,
    hasActiveInstance: () -> Boolean,
) {
    private data class PendingLaunch(val instanceId: String, val run: () -> Unit)

    val wireless = WirelessSetup(app, uiScope, hasActiveInstance)

    private val _launchCheck = MutableStateFlow<HostLaunchCheck?>(null)
    val launchCheck: StateFlow<HostLaunchCheck?> = _launchCheck.asStateFlow()

    private var pendingLaunch: PendingLaunch? = null
    private var checkJob: Job? = null

    fun checkBeforeLaunch(instanceId: String, launch: () -> Unit) {
        uiScope.launch {
            if (pendingLaunch != null) return@launch
            pendingLaunch = PendingLaunch(instanceId, launch)
            recheckHostSetup()
        }
    }

    fun recheckHostSetup() {
        val pending = pendingLaunch ?: return
        if (wireless.state.value.visible) return
        checkJob?.cancel()
        checkJob = uiScope.launch {
            val api = controller.observe(pending.instanceId).value.metadata?.apiLevel
            val result = withContext(Dispatchers.IO) {
                app.readProcessLimit().checkLaunch(api, wireless.hasVerifiedLimit(), wireless::hasCurrentKernelInfo)
            }
            if (result.ready) {
                completeLaunchCheck(true)
            } else {
                _launchCheck.value = result
            }
        }
    }

    fun prepareAndStart() {
        val action = pendingLaunch ?: return
        val check = _launchCheck.value ?: return
        checkJob?.cancel()
        wireless.prepareLaunch(check.needsKernelInfo, check.needsLimit) {
            if (pendingLaunch === action) completeLaunchCheck(true)
        }
    }

    fun completeLaunchCheck(proceed: Boolean) {
        val action = pendingLaunch ?: return
        pendingLaunch = null
        checkJob?.cancel()
        _launchCheck.value = null
        if (proceed) action.run()
    }

    fun recommendedGuestDisplay(): Triple<Int, Int, Int> {
        val wm = app.getSystemService(WindowManager::class.java)
        val (rawW, rawH) = if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.maximumWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm?.defaultDisplay?.getRealMetrics(dm)
            (if (dm.widthPixels > 0) dm.widthPixels else 720) to (if (dm.heightPixels > 0) dm.heightPixels else 1440)
        }
        return computeRecommendedDisplaySize(rawW, rawH)
    }

    fun close() {
        wireless.close()
    }
}
