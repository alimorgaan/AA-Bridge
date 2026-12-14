package dev.caraalink.aa

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

enum class DrivingState {
    PARKED,
    DRIVING,
}

enum class DrivingMode {
    AUTO_GPS,
    ALWAYS_PARKED,
}

/**
 * Process-wide reactive holder for the effective AA driving state (`PARKED` /
 * `DRIVING`) and live mode-switch notifications between the UI and active
 * [AaSessionProbe] sessions.
 */
object DrivingStatusHolder {
    @Volatile
    var currentState: DrivingState = DrivingState.PARKED
        private set

    private val stateListeners = CopyOnWriteArrayList<(DrivingState) -> Unit>()
    private val modeListeners = CopyOnWriteArrayList<(DrivingMode) -> Unit>()

    fun updateState(state: DrivingState) {
        if (currentState == state) return
        currentState = state
        stateListeners.forEach { it(state) }
    }

    fun notifyModeChanged(mode: DrivingMode) {
        if (mode == DrivingMode.ALWAYS_PARKED) {
            updateState(DrivingState.PARKED)
        }
        modeListeners.forEach { it(mode) }
    }

    fun addStateListener(listener: (DrivingState) -> Unit) {
        stateListeners.add(listener)
    }

    fun removeStateListener(listener: (DrivingState) -> Unit) {
        stateListeners.remove(listener)
    }

    fun addModeListener(listener: (DrivingMode) -> Unit) {
        modeListeners.add(listener)
    }

    fun removeModeListener(listener: (DrivingMode) -> Unit) {
        modeListeners.remove(listener)
    }
}

/**
 * Pure-Kotlin location sample so [DrivingStateTracker] can be unit-tested on
 * the JVM without Android framework stubs or `Thread.sleep`.
 */
data class MotionFix(
    val speedMps: Float?,
    val accuracyMeters: Float?,
    val latitude: Double = 0.0,
    val longitude: Double = 0.0,
    val fixTimeMs: Long? = null,
)

/**
 * Thread-safe, hysteresis-guarded motion state machine (`PARKED` <-> `DRIVING`)
 * driven by phone GPS speed (with Haversine distance/time fallback when
 * `hasSpeed()` is false).
 */
class DrivingStateTracker(
    private val clock: () -> Long = { System.currentTimeMillis() },
    initialMode: DrivingMode = DrivingMode.AUTO_GPS,
    private val onStateChanged: (DrivingState) -> Unit = {},
) {

    private data class PositionSample(
        val latitude: Double,
        val longitude: Double,
        val timeMs: Long,
    )

    private val lock = Any()

    @Volatile
    private var state: DrivingState = DrivingState.PARKED
    private var gpsState: DrivingState = DrivingState.PARKED
    private var mode: DrivingMode = initialMode
    private var highSpeedSinceMs: Long? = null
    private var lowSpeedSinceMs: Long? = null
    private var lastValidFixAtMs: Long? = null
    private var lastPosition: PositionSample? = null

    val currentState: DrivingState
        get() = state

    fun setMode(newMode: DrivingMode) {
        val now = clock()
        var transitionedTo: DrivingState? = null
        synchronized(lock) {
            if (mode == newMode) return
            mode = newMode
            val nextEffective = if (newMode == DrivingMode.ALWAYS_PARKED) {
                DrivingState.PARKED
            } else {
                val lastFix = lastValidFixAtMs
                if (lastFix == null || (now - lastFix) > SIGNAL_LOSS_HOLD_MS) {
                    gpsState = DrivingState.PARKED
                    highSpeedSinceMs = null
                    lowSpeedSinceMs = null
                    lastPosition = null
                }
                gpsState
            }
            if (state != nextEffective) {
                state = nextEffective
                transitionedTo = nextEffective
            }
        }
        transitionedTo?.let(onStateChanged)
    }

    fun currentMode(): DrivingMode = synchronized(lock) { mode }

    fun reset() {
        synchronized(lock) {
            state = DrivingState.PARKED
            gpsState = DrivingState.PARKED
            highSpeedSinceMs = null
            lowSpeedSinceMs = null
            lastValidFixAtMs = null
            lastPosition = null
        }
    }

    fun onLocation(location: Location): DrivingState {
        val fix = MotionFix(
            speedMps = if (location.hasSpeed()) location.speed else null,
            accuracyMeters = if (location.hasAccuracy()) location.accuracy else null,
            latitude = location.latitude,
            longitude = location.longitude,
            fixTimeMs = location.time.takeIf { it > 0L },
        )
        return onLocationFix(fix)
    }

    fun onLocationFix(fix: MotionFix): DrivingState {
        val now = clock()
        var transitionedTo: DrivingState? = null
        val resultingState: DrivingState

        synchronized(lock) {
            val acc = fix.accuracyMeters
            if (acc != null && (!acc.isFinite() || acc < 0f || acc > MAX_ACCURACY_METERS)) {
                return state
            }

            val previousFixAt = lastValidFixAtMs
            if (previousFixAt != null && (now - previousFixAt) > SIGNAL_LOSS_HOLD_MS) {
                // Signal lost (e.g. tunnel): hold current GPS state and restart transition windows.
                highSpeedSinceMs = null
                lowSpeedSinceMs = null
                lastPosition = null
            }
            lastValidFixAtMs = now

            val resolvedSpeed = resolveSpeedMpsLocked(fix, now)
            if (resolvedSpeed != null) {
                when (gpsState) {
                    DrivingState.PARKED -> {
                        if (resolvedSpeed >= ENTER_DRIVING_SPEED_MPS) {
                            val since = highSpeedSinceMs ?: now.also { highSpeedSinceMs = it }
                            if (now - since >= ENTER_DRIVING_DURATION_MS) {
                                gpsState = DrivingState.DRIVING
                                highSpeedSinceMs = null
                                lowSpeedSinceMs = null
                            }
                        } else {
                            highSpeedSinceMs = null
                        }
                    }

                    DrivingState.DRIVING -> {
                        if (resolvedSpeed <= EXIT_DRIVING_SPEED_MPS) {
                            val since = lowSpeedSinceMs ?: now.also { lowSpeedSinceMs = it }
                            if (now - since >= EXIT_DRIVING_DURATION_MS) {
                                gpsState = DrivingState.PARKED
                                lowSpeedSinceMs = null
                                highSpeedSinceMs = null
                            }
                        } else {
                            lowSpeedSinceMs = null
                        }
                    }
                }
            }

            val nextEffective = if (mode == DrivingMode.ALWAYS_PARKED) DrivingState.PARKED else gpsState
            if (nextEffective != state) {
                state = nextEffective
                transitionedTo = nextEffective
            }
            resultingState = state
        }

        transitionedTo?.let(onStateChanged)
        return resultingState
    }

    private fun resolveSpeedMpsLocked(fix: MotionFix, now: Long): Float? {
        val sampleTime = fix.fixTimeMs ?: now
        val rawSpeed = fix.speedMps
        if (rawSpeed != null) {
            if (!rawSpeed.isFinite() || rawSpeed < 0f) return null
            if (lastPosition == null || sampleTime >= lastPosition!!.timeMs) {
                lastPosition = PositionSample(fix.latitude, fix.longitude, sampleTime)
            }
            return rawSpeed
        }

        val prev = lastPosition
        if (prev == null) {
            lastPosition = PositionSample(fix.latitude, fix.longitude, sampleTime)
            return null
        }

        val dtMs = sampleTime - prev.timeMs
        if (dtMs <= 0L) {
            return null
        }
        lastPosition = PositionSample(fix.latitude, fix.longitude, sampleTime)
        if (dtMs > SIGNAL_LOSS_HOLD_MS) {
            return null
        }
        val meters = distanceMeters(prev.latitude, prev.longitude, fix.latitude, fix.longitude)
        return (meters / (dtMs / 1000.0)).toFloat()
    }

    companion object {
        const val ENTER_DRIVING_SPEED_MPS = 1.4f
        const val ENTER_DRIVING_DURATION_MS = 1_500L
        const val EXIT_DRIVING_SPEED_MPS = 0.55f
        const val EXIT_DRIVING_DURATION_MS = 4_000L
        const val MAX_ACCURACY_METERS = 35f
        const val SIGNAL_LOSS_HOLD_MS = 5_000L
        const val MIN_UPDATE_INTERVAL_MS = 500L

        private const val EARTH_RADIUS_METERS = 6_371_000.0

        fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val phi1 = Math.toRadians(lat1)
            val phi2 = Math.toRadians(lat2)
            val dPhi = Math.toRadians(lat2 - lat1)
            val dLambda = Math.toRadians(lon2 - lon1)
            val a = sin(dPhi / 2) * sin(dPhi / 2) +
                cos(phi1) * cos(phi2) * sin(dLambda / 2) * sin(dLambda / 2)
            val c = 2 * atan2(sqrt(a), sqrt(1 - a))
            return EARTH_RADIUS_METERS * c
        }
    }
}

/**
 * Binds Android's [LocationManager] to a [DrivingStateTracker] only while an
 * AA session is active and motion sensors are subscribed.
 */
class AndroidLocationMotionSource(
    private val context: Context,
    private val tracker: DrivingStateTracker,
    private val log: (String) -> Unit,
    private val onLocationSample: (Location) -> Unit = {},
) {

    companion object {
        private const val TAG = "MotionLocationSource"
    }

    private val lock = Any()
    private var started = false
    private var warnedMissingPermission = false
    private var warnedNoProvider = false
    private var locationManager: LocationManager? = null

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            onLocationSample(location)
            tracker.onLocation(location)
        }

        @Deprecated("Deprecated in API 29")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

        override fun onProviderEnabled(provider: String) {}

        override fun onProviderDisabled(provider: String) {}
    }

    fun start() {
        synchronized(lock) {
            if (started) return
            if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                if (!warnedMissingPermission) {
                    warnedMissingPermission = true
                    val msg = "ACCESS_FINE_LOCATION not granted -- keeping driving state PARKED"
                    Log.w(TAG, msg)
                    log(msg)
                }
                return
            }

            val lm = context.getSystemService(LocationManager::class.java)
            if (lm == null) {
                if (!warnedNoProvider) {
                    warnedNoProvider = true
                    Log.w(TAG, "LocationManager unavailable -- keeping driving state PARKED")
                    log("LocationManager unavailable -- keeping driving state PARKED")
                }
                return
            }

            val provider = selectProvider(lm)
            if (provider == null) {
                if (!warnedNoProvider) {
                    warnedNoProvider = true
                    val msg = "No suitable location provider available -- keeping driving state PARKED"
                    Log.w(TAG, msg)
                    log(msg)
                }
                return
            }

            try {
                lm.requestLocationUpdates(
                    provider,
                    DrivingStateTracker.MIN_UPDATE_INTERVAL_MS,
                    0f,
                    listener,
                    Looper.getMainLooper(),
                )
                locationManager = lm
                started = true
                log("Started GPS motion updates via provider=$provider")
            } catch (e: SecurityException) {
                if (!warnedMissingPermission) {
                    warnedMissingPermission = true
                    val msg = "Location permission rejected (${e.message}) -- keeping driving state PARKED"
                    Log.w(TAG, msg)
                    log(msg)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start location updates: ${e.message}")
                log("Failed to start location updates: ${e.message}")
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            if (!started) return
            started = false
            runCatching { locationManager?.removeUpdates(listener) }
            locationManager = null
            log("Stopped GPS motion updates")
        }
    }

    private fun selectProvider(lm: LocationManager): String? {
        val providers = runCatching { lm.allProviders }.getOrNull().orEmpty()
        if (LocationManager.GPS_PROVIDER in providers) return LocationManager.GPS_PROVIDER
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && LocationManager.FUSED_PROVIDER in providers) {
            return LocationManager.FUSED_PROVIDER
        }
        return null
    }
}
