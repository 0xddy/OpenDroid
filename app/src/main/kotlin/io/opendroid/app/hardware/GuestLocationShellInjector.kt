package io.opendroid.app.hardware

import io.opendroid.bridge.location.LocationGuestSink
import io.opendroid.engine.api.ContainerEngine
import io.opendroid.engine.api.InstanceId
import io.opendroid.engine.api.LocationSample
import java.util.Locale

/**
 * Injects real host LocationManager updates into the running Android 13 guest's standard
 * LocationManagerService (`cmd location providers`), checking exit codes on every command.
 */
class GuestLocationShellInjector(
    private val engineProvider: () -> ContainerEngine,
) : LocationGuestSink {

    override suspend fun onLocationSessionStarted(instanceId: InstanceId, isCoarseOnly: Boolean): Result<Unit> {
        val engine = engineProvider()
        val flags = if (isCoarseOnly) {
            "--requiresNetwork"
        } else {
            "--requiresSatellite --supportsAltitude --supportsSpeed --supportsBearing"
        }
        val script = "appops set --uid 0 android:mock_location allow && " +
            "cmd location set-location-enabled true && " +
            "(cmd location providers remove-test-provider gps 2>/dev/null || true) && " +
            "cmd location providers add-test-provider gps $flags && " +
            "cmd location providers set-test-provider-enabled gps true"
        val res = engine.exec(instanceId, listOf("/system/bin/sh", "-c", script), timeoutMs = 8_000L)
        return if (res.exitCode == 0) {
            Result.success(Unit)
        } else {
            val detail = (res.error + " " + res.output).lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("WARNING: linker:") }
                ?: "exit=${res.exitCode}"
            Result.failure(IllegalStateException("容器定位提供器初始化失败：$detail"))
        }
    }

    override suspend fun onLocationSample(instanceId: InstanceId, sample: LocationSample): Result<Unit> {
        val engine = engineProvider()
        val latLon = String.format(Locale.ROOT, "%.6f,%.6f", sample.latitude, sample.longitude)
        val acc = String.format(Locale.ROOT, "%.1f", sample.accuracyMeters.coerceAtLeast(1f))
        val res = engine.exec(
            instanceId,
            listOf(
                "cmd",
                "location",
                "providers",
                "set-test-provider-location",
                "gps",
                "--location",
                latLon,
                "--accuracy",
                acc,
                "--time",
                sample.timestampMs.toString(),
            ),
            timeoutMs = 5_000L,
        )
        return if (res.exitCode == 0) {
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException("容器定位注入失败（exit=${res.exitCode}）"))
        }
    }

    override suspend fun onLocationSessionStopped(instanceId: InstanceId) {
        val engine = engineProvider()
        engine.exec(
            instanceId,
            listOf("/system/bin/sh", "-c", "cmd location providers remove-test-provider gps 2>/dev/null || true"),
            timeoutMs = 3_000L,
        )
    }
}
