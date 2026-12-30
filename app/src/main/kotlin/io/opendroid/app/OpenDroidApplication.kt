package io.opendroid.app

import android.app.Application
import android.os.Build
import android.os.StatFs
import android.system.Os
import android.system.OsConstants
import android.view.Surface
import io.opendroid.engine.api.ContainerEngine
import io.opendroid.engine.api.DisplayStats
import io.opendroid.engine.wayondroid.WayondroidDisplayBinding
import io.opendroid.engine.wayondroid.WayondroidEngine
import io.opendroid.engine.wayondroid.WayondroidHostProbe
import io.opendroid.engine.wayondroid.WayondroidRuntimeConfig
import io.opendroid.image.DefaultImageManager
import io.opendroid.image.HostImageEnvironment
import io.opendroid.instance.DefaultInstanceController
import io.opendroid.instance.InstanceController
import io.opendroid.permission.PermissionPolicyManager
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Neutral display connector abstraction consumed by the UI layer so Compose screens
 * never import engine-specific classes directly.
 */
interface DisplaySession {
    fun open(bufferPath: String, refreshHz: Int): Boolean
    fun attachSurface(surface: Surface)
    fun detachSurface()
    fun pollStats(): DisplayStats
    fun close()
}

data class HostCompatibilityReport(
    val deviceModel: String,
    val androidRelease: String,
    val apiLevel: Int,
    val supportedAbis: List<String>,
    val pageSizeBytes: Int,
    val freeStorageBytes: Long,
    val missingBinaries: List<String>,
    val nativeLoaded: Boolean,
    val hostProbeSummary: String,
) {
    val isCompatible: Boolean
        get() = "arm64-v8a" in supportedAbis &&
            pageSizeBytes == 4096 &&
            missingBinaries.isEmpty() &&
            nativeLoaded
}

class OpenDroidApplication : Application() {
    val appScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    lateinit var instancesDir: File
        private set
    lateinit var vromsDir: File
        private set
    lateinit var permissions: PermissionPolicyManager
        private set
    lateinit var hardwareBroker: CompositeHardwareBroker
        private set
    lateinit var controller: InstanceController
        private set

    private lateinit var engine: ContainerEngine

    override fun onCreate() {
        super.onCreate()
        instancesDir = File(filesDir, "instances").apply { mkdirs() }
        vromsDir = (getExternalFilesDir("vroms") ?: File(filesDir, "vroms")).apply { mkdirs() }

        permissions = PermissionPolicyManager()
        hardwareBroker = CompositeHardwareBroker(permissions)

        val debugSocket = if (BuildConfig.DEBUG) File(filesDir, "opendroid-rootless.sock").absolutePath else null
        // Dependency assembly point: concrete engine created here and passed as ContainerEngine.
        engine = WayondroidEngine(
            runtimeConfig = WayondroidRuntimeConfig(
                instancesBaseDir = instancesDir.absolutePath,
                nativeLibraryDir = applicationInfo.nativeLibraryDir,
                debugSocketPath = debugSocket,
            ),
            scope = appScope,
        )

        controller = DefaultInstanceController(
            engine = engine,
            imageManager = DefaultImageManager(),
            permissions = permissions,
            hardwareBroker = hardwareBroker,
            instancesRootDir = instancesDir,
            hostEnvironmentProvider = ::currentHostImageEnvironment,
            scope = appScope,
        )

        appScope.launch {
            controller.loadExistingInstances()
        }
    }

    fun createDisplaySession(): DisplaySession {
        val binding = WayondroidDisplayBinding()
        return object : DisplaySession {
            override fun open(bufferPath: String, refreshHz: Int): Boolean = binding.open(bufferPath, refreshHz)
            override fun attachSurface(surface: Surface) = binding.attachSurface(surface)
            override fun detachSurface() = binding.detachSurface()
            override fun pollStats(): DisplayStats = binding.pollStats()
            override fun close() = binding.close()
        }
    }

    fun currentHostImageEnvironment(): HostImageEnvironment {
        val pageSize = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE).toInt() }.getOrDefault(4096)
        val freeBytes = runCatching { StatFs(instancesDir.absolutePath).availableBytes }.getOrDefault(0L)
        return HostImageEnvironment(
            supportedAbis = Build.SUPPORTED_ABIS.toSet(),
            pageSizeBytes = pageSize,
            freeStorageBytes = freeBytes,
        )
    }

    fun hostCompatibilityReport(): HostCompatibilityReport {
        val env = currentHostImageEnvironment()
        val missing = WayondroidHostProbe.verifyRequiredBinaries(applicationInfo.nativeLibraryDir)
        return HostCompatibilityReport(
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
            androidRelease = Build.VERSION.RELEASE,
            apiLevel = Build.VERSION.SDK_INT,
            supportedAbis = Build.SUPPORTED_ABIS.toList(),
            pageSizeBytes = env.pageSizeBytes,
            freeStorageBytes = env.freeStorageBytes,
            missingBinaries = missing,
            nativeLoaded = WayondroidHostProbe.isNativeLoaded,
            hostProbeSummary = WayondroidHostProbe.hostProbeText(),
        )
    }
}
