package com.navi.phantom.loader

import android.location.Location
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import com.navi.phantom.shared.ConfigKeys
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ThreadLocalRandom
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Shared utility for creating realistic fake Location data from the manager's config bundle.
 * Derives speed and bearing from consecutive fixes, keeps elapsedRealtimeNanos anchored to
 * real boot time via [SystemClock.elapsedRealtimeNanos] plus offset, and keeps horizontal
 * accuracy, vertical accuracy, and satellite extras mutually consistent.
 */
object LocationHelper {

    private val random: ThreadLocalRandom get() = ThreadLocalRandom.current()

    private const val EARTH_RADIUS_METERS = 6_371_000.0
    private const val MIN_MOVING_DISTANCE_METERS = 0.2
    private const val MIN_WALKING_SPEED_MPS = 0.4f
    private const val MAX_WALKING_SPEED_MPS = 2.2f

    /** Tracks Location objects we created, so LocationHook can skip them. */
    private val phantomLocations: MutableSet<Location> = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap())
    )

    /** Check if a Location object was created by us (no hooked method calls — safe from recursion). */
    fun isPhantom(location: Location): Boolean = phantomLocations.contains(location)

    // Short-lived cache to avoid repeated IPC calls when an app reads
    // multiple Location fields in quick succession
    private var cachedConfig: Bundle? = null
    private var cacheTimestamp = 0L
    private const val CACHE_TTL_MS = 1000L

    /** Volatile fast-path flag — avoids lock acquisition when spoofing is inactive. */
    @Volatile
    var isActive: Boolean = false
        private set

    // Kinematics state across consecutive fixes
    private val kinematicsLock = Any()
    private var lastLat: Double? = null
    private var lastLng: Double? = null
    private var lastElapsedNanos: Long = 0L
    private var lastBearing: Float = 0f

    data class SpoofedFix(
        val latitude: Double,
        val longitude: Double,
        val altitude: Double,
        val accuracy: Float,
        val speed: Float,
        val bearing: Float,
        val verticalAccuracy: Float,
        val speedAccuracy: Float,
        val bearingAccuracy: Float,
        val time: Long,
        val elapsedRealtimeNanos: Long,
        val satellites: Int,
        val maxCn0: Int,
        val meanCn0: Int
    )

    /**
     * Get the active location config from the manager via IPC.
     * Returns null if no active location is assigned for this app.
     */
    @Synchronized
    fun getConfig(): Bundle? {
        val now = System.currentTimeMillis()
        val cached = cachedConfig
        if (cached != null && now - cacheTimestamp < CACHE_TTL_MS) {
            val active = cached.getBoolean(ConfigKeys.HAS_LOCATION, false)
            isActive = active
            return if (active) cached else null
        }

        val config = try {
            LSPApplication.applicationService?.configBundle
        } catch (_: Exception) {
            null
        }
        cachedConfig = config
        cacheTimestamp = now

        val active = config != null && config.getBoolean(ConfigKeys.HAS_LOCATION, false)
        isActive = active
        return if (active) config else null
    }

    /**
     * Generates a realistic, mutually consistent [SpoofedFix] from the given config bundle.
     */
    fun generateSpoofedFix(config: Bundle): SpoofedFix {
        val baseLat = config.getDouble(ConfigKeys.LATITUDE)
        val baseLng = config.getDouble(ConfigKeys.LONGITUDE)
        val baseAlt = if (config.containsKey(ConfigKeys.ALTITUDE)) config.getDouble(ConfigKeys.ALTITUDE) else 0.0
        val baseAccuracy = config.getFloat(ConfigKeys.ACCURACY, 5f).coerceAtLeast(1f)
        val configuredSpeed = config.getFloat(ConfigKeys.SPEED, 0f)
        val configuredBearing = config.getFloat(ConfigKeys.BEARING, 0f)

        val lat = baseLat + random.nextGaussian() * 0.000008
        val lng = baseLng + random.nextGaussian() * 0.000008
        val alt = baseAlt + random.nextGaussian() * 2.5

        // Follow real boot time via SystemClock.elapsedRealtimeNanos() plus a small positive offset,
        // and guarantee monotonicity across consecutive fixes.
        val bootNanos = SystemClock.elapsedRealtimeNanos()
        val offsetNanos = random.nextLong(5_000L, 50_000L)
        val nowWallMs = System.currentTimeMillis() + random.nextInt(40) - 20

        val derivedSpeed: Float
        val derivedBearing: Float
        val elapsedNanos: Long

        synchronized(kinematicsLock) {
            val candidateElapsed = bootNanos + offsetNanos
            elapsedNanos = if (lastElapsedNanos > 0L && candidateElapsed <= lastElapsedNanos) {
                lastElapsedNanos + 1_000_000L
            } else {
                candidateElapsed
            }

            val prevLat = lastLat
            val prevLng = lastLng
            val prevElapsed = lastElapsedNanos

            if (prevLat != null && prevLng != null && prevElapsed > 0L) {
                val distanceMeters = haversineMeters(prevLat, prevLng, lat, lng)
                val dtSeconds = ((elapsedNanos - prevElapsed) / 1_000_000_000.0).coerceAtLeast(0.1)

                if (distanceMeters > MIN_MOVING_DISTANCE_METERS) {
                    val rawSpeed = (distanceMeters / dtSeconds).toFloat()
                    derivedSpeed = rawSpeed.coerceIn(MIN_WALKING_SPEED_MPS, MAX_WALKING_SPEED_MPS)
                    val rawBearing = computeBearingDegrees(prevLat, prevLng, lat, lng)
                    derivedBearing = normalizeBearing(rawBearing + random.nextFloat() * 6f - 3f)
                } else if (configuredSpeed > 0f) {
                    derivedSpeed = configuredSpeed.coerceIn(MIN_WALKING_SPEED_MPS, MAX_WALKING_SPEED_MPS)
                    val b = if (configuredBearing != 0f) configuredBearing else lastBearing
                    derivedBearing = normalizeBearing(b + random.nextFloat() * 6f - 3f)
                } else {
                    derivedSpeed = 0f
                    derivedBearing = if (lastBearing != 0f) {
                        normalizeBearing(lastBearing + random.nextFloat() * 4f - 2f)
                    } else {
                        random.nextFloat() * 360f
                    }
                }
            } else {
                derivedSpeed = if (configuredSpeed > 0f) {
                    configuredSpeed.coerceIn(MIN_WALKING_SPEED_MPS, MAX_WALKING_SPEED_MPS)
                } else {
                    0f
                }
                derivedBearing = if (configuredBearing != 0f) {
                    normalizeBearing(configuredBearing)
                } else {
                    random.nextFloat() * 360f
                }
            }

            lastLat = lat
            lastLng = lng
            lastElapsedNanos = elapsedNanos
            lastBearing = derivedBearing
        }

        // Keep satellite count, SNR, horizontal accuracy, and vertical accuracy mutually consistent.
        val satellites = 8 + random.nextInt(6) // 8..13 satellites
        val meanCn0 = 24 + (satellites - 8) * 2 + random.nextInt(5)
        val maxCn0 = meanCn0 + 6 + random.nextInt(6)

        val qualityFactor = 11f / satellites.toFloat()
        val accuracy = (baseAccuracy * qualityFactor + random.nextFloat() * 2f - 1f)
            .coerceIn(2.0f, 35.0f)
        val verticalAccuracy = (accuracy * (1.35f + random.nextFloat() * 0.45f))
            .coerceAtLeast(3.0f)
        val speedAccuracy = if (derivedSpeed > 0f) {
            0.2f + random.nextFloat() * 0.35f
        } else {
            0.1f + random.nextFloat() * 0.15f
        }
        val bearingAccuracy = if (derivedSpeed > 0f) {
            4f + random.nextFloat() * 8f
        } else {
            15f + random.nextFloat() * 15f
        }

        return SpoofedFix(
            latitude = lat,
            longitude = lng,
            altitude = alt,
            accuracy = accuracy,
            speed = derivedSpeed,
            bearing = derivedBearing,
            verticalAccuracy = verticalAccuracy,
            speedAccuracy = speedAccuracy,
            bearingAccuracy = bearingAccuracy,
            time = nowWallMs,
            elapsedRealtimeNanos = elapsedNanos,
            satellites = satellites,
            maxCn0 = maxCn0,
            meanCn0 = meanCn0
        )
    }

    /**
     * Create a realistic fake Location object from config data.
     */
    fun createFakeLocation(provider: String = "gps"): Location? {
        val config = getConfig() ?: return null
        return createFakeLocation(provider, config)
    }

    fun createFakeLocation(provider: String, config: Bundle): Location {
        val fix = generateSpoofedFix(config)

        return Location(provider).apply {
            latitude = fix.latitude
            longitude = fix.longitude
            accuracy = fix.accuracy
            altitude = fix.altitude
            speed = fix.speed
            bearing = fix.bearing
            time = fix.time
            elapsedRealtimeNanos = fix.elapsedRealtimeNanos

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                verticalAccuracyMeters = fix.verticalAccuracy
                speedAccuracyMetersPerSecond = fix.speedAccuracy
                bearingAccuracyDegrees = fix.bearingAccuracy
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                elapsedRealtimeUncertaintyNanos =
                    30_000_000.0 + random.nextDouble() * 40_000_000.0
            }

            extras = Bundle().apply {
                putInt("satellites", fix.satellites)
                putInt("maxCn0", fix.maxCn0)
                putInt("meanCn0", fix.meanCn0)
            }
        }.also { phantomLocations.add(it) }
    }

    private fun haversineMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLng = Math.toRadians(lng2 - lng1)
        val rLat1 = Math.toRadians(lat1)
        val rLat2 = Math.toRadians(lat2)

        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(rLat1) * cos(rLat2) * sin(dLng / 2) * sin(dLng / 2)
        val c = 2 * atan2(sqrt(a), sqrt(1 - a))
        return EARTH_RADIUS_METERS * c
    }

    private fun computeBearingDegrees(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Float {
        val rLat1 = Math.toRadians(lat1)
        val rLat2 = Math.toRadians(lat2)
        val dLng = Math.toRadians(lng2 - lng1)

        val y = sin(dLng) * cos(rLat2)
        val x = cos(rLat1) * sin(rLat2) - sin(rLat1) * cos(rLat2) * cos(dLng)
        val deg = Math.toDegrees(atan2(y, x)).toFloat()
        return normalizeBearing(deg)
    }

    private fun normalizeBearing(deg: Float): Float = ((deg % 360f) + 360f) % 360f
}
