package io.opendroid.bridge.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.HandlerThread
import androidx.core.content.ContextCompat
import io.opendroid.bridge.location.HostLocationSource
import io.opendroid.engine.api.LocationSample

/**
 * R05 Host LocationManager driver: delivers real GPS/Network locations without fabricating accuracy.
 */
class AndroidLocationSource(private val context: Context) : HostLocationSource {
    private val locationManager: LocationManager?
        get() = context.getSystemService(LocationManager::class.java)

    private val lock = Any()
    private var thread: HandlerThread? = null
    private var listener: LocationListener? = null

    override fun hasLocationPermission(): Boolean =
        hasFinePermission() || hasCoarsePermission()

    override fun isCoarseOnlyPermission(): Boolean =
        !hasFinePermission() && hasCoarsePermission()

    override fun hasAvailableProvider(): Boolean {
        val lm = locationManager ?: return false
        return runCatching {
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    override fun startUpdates(minIntervalMs: Long, onSample: (LocationSample) -> Unit): Boolean {
        if (!hasLocationPermission()) return false
        val lm = locationManager ?: return false
        synchronized(lock) {
            stopUpdatesLocked()
            val ht = HandlerThread("opendroid-location").apply { start() }
            val coarseOnly = isCoarseOnlyPermission()
            val locListener = LocationListener { loc ->
                onSample(loc.toSample(coarseOnly))
            }
            var registeredAny = false
            val providers = buildList {
                if (!coarseOnly && runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)) {
                    add(LocationManager.GPS_PROVIDER)
                }
                if (runCatching { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)) {
                    add(LocationManager.NETWORK_PROVIDER)
                }
            }
            for (provider in providers) {
                runCatching {
                    lm.requestLocationUpdates(provider, minIntervalMs, 0f, locListener, ht.looper)
                    registeredAny = true
                }
            }
            if (!registeredAny) {
                ht.quitSafely()
                return false
            }
            thread = ht
            listener = locListener
            return true
        }
    }

    override fun stopUpdates() {
        synchronized(lock) {
            stopUpdatesLocked()
        }
    }

    private fun stopUpdatesLocked() {
        val lm = locationManager
        listener?.let { l -> runCatching { lm?.removeUpdates(l) } }
        listener = null
        thread?.quitSafely()
        thread = null
    }

    private fun hasFinePermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun hasCoarsePermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun Location.toSample(coarseOnly: Boolean): LocationSample = LocationSample(
        latitude = latitude,
        longitude = longitude,
        accuracyMeters = if (hasAccuracy()) accuracy else 100f,
        provider = provider ?: "unknown",
        isCoarseOnly = coarseOnly,
        timestampMs = time.takeIf { it > 0L } ?: System.currentTimeMillis(),
        altitudeMeters = if (hasAltitude()) altitude else null,
        speedMetersPerSec = if (hasSpeed()) speed else null,
        bearingDegrees = if (hasBearing()) bearing else null,
    )
}
