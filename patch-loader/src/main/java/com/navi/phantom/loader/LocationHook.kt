package com.navi.phantom.loader

import android.location.Location
import android.os.Build
import android.os.Bundle
import co.touchlab.kermit.Logger
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import java.util.Collections
import java.util.WeakHashMap

/**
 * Hooks individual Location object methods to return spoofed values.
 * This ensures that even if an app gets a Location object from somewhere
 * we didn't hook, the coordinates it reads are still spoofed.
 *
 * Skips Location objects already created by [LocationHelper.createFakeLocation]
 * (tracked via [LocationHelper.isPhantom]) to preserve their jitter values
 * and avoid unnecessary IPC.
 */
object LocationHook {

    private val log = Logger.withTag("Phantom-Location")

    /** Cached extras bundles per Location object to avoid returning different values on repeated reads. */
    private val cachedExtras: MutableMap<Location, Bundle> = Collections.synchronizedMap(WeakHashMap())

    private val cachedFixes: MutableMap<Location, LocationHelper.SpoofedFix> =
        Collections.synchronizedMap(WeakHashMap())

    private fun getOrCreateFix(location: Location, config: Bundle): LocationHelper.SpoofedFix {
        return cachedFixes.getOrPut(location) {
            LocationHelper.generateSpoofedFix(config)
        }
    }

    @JvmStatic
    fun apply() {
        // Core coordinate getters — consistent per Location instance
        hookFixField("getLatitude") { it.latitude }
        hookFixField("getLongitude") { it.longitude }
        hookFixField("getAltitude") { it.altitude }
        hookFixField("getAccuracy") { it.accuracy }
        hookFixField("getSpeed") { it.speed }
        hookFixField("getBearing") { it.bearing }

        // Provider — return "gps" to match what createFakeLocation sets
        hookMethod("getProvider") { _ -> "gps" }

        // has* checks — return true so apps see complete location data
        hookBoolean("hasAccuracy")
        hookBoolean("hasAltitude")
        hookBoolean("hasSpeed")
        hookBoolean("hasBearing")

        // API 26+ accuracy fields
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            hookFixField("getVerticalAccuracyMeters") { it.verticalAccuracy }
            hookFixField("getSpeedAccuracyMetersPerSecond") { it.speedAccuracy }
            hookFixField("getBearingAccuracyDegrees") { it.bearingAccuracy }
            hookBoolean("hasVerticalAccuracy")
            hookBoolean("hasSpeedAccuracy")
            hookBoolean("hasBearingAccuracy")
        }

        // Hook getTime and getElapsedRealtimeNanos
        hookFixField("getTime") { it.time }
        hookFixField("getElapsedRealtimeNanos") { it.elapsedRealtimeNanos }

        // Hook getExtras to return satellite bundle consistent with accuracy/verticalAccuracy
        try {
            XposedHelpers.findAndHookMethod(
                Location::class.java, "getExtras",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam<*>) {
                        if (shouldSkip(param)) return
                        val location = param.thisObject as Location
                        val config = LocationHelper.getConfig() ?: return
                        val fix = getOrCreateFix(location, config)
                        param.result = cachedExtras.getOrPut(location) {
                            Bundle().apply {
                                putInt("satellites", fix.satellites)
                                putInt("maxCn0", fix.maxCn0)
                                putInt("meanCn0", fix.meanCn0)
                            }
                        }
                    }
                }
            )
            log.d { "Hooked Location.getExtras()" }
        } catch (t: Throwable) {
            log.w(t) { "Failed to hook Location.getExtras()" }
        }
    }

    /** Check if we should skip this Location (already fake, or spoofing inactive). */
    private fun shouldSkip(param: XC_MethodHook.MethodHookParam<*>): Boolean {
        if (!LocationHelper.isActive) return true
        val location = param.thisObject as? Location ?: return true
        return LocationHelper.isPhantom(location)
    }

    /** Hook a getter that reads from a cached SpoofedFix for this Location instance. */
    private fun hookFixField(methodName: String, extractor: (LocationHelper.SpoofedFix) -> Any) {
        try {
            XposedHelpers.findAndHookMethod(
                Location::class.java, methodName,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam<*>) {
                        if (shouldSkip(param)) return
                        val location = param.thisObject as? Location ?: return
                        val config = LocationHelper.getConfig() ?: return
                        val fix = getOrCreateFix(location, config)
                        param.result = extractor(fix)
                    }
                }
            )
            log.d { "Hooked Location.$methodName()" }
        } catch (t: Throwable) {
            log.w(t) { "Failed to hook Location.$methodName()" }
        }
    }

    /** Hook a getter that reads from the config bundle. */
    private fun hookMethod(methodName: String, valueProvider: (Bundle) -> Any) {
        try {
            XposedHelpers.findAndHookMethod(
                Location::class.java, methodName,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam<*>) {
                        if (shouldSkip(param)) return
                        val config = LocationHelper.getConfig() ?: return
                        param.result = valueProvider(config)
                    }
                }
            )
            log.d { "Hooked Location.$methodName()" }
        } catch (t: Throwable) {
            log.w(t) { "Failed to hook Location.$methodName()" }
        }
    }

    /** Hook a has* method to return true when spoofing is active. */
    private fun hookBoolean(methodName: String) {
        try {
            XposedHelpers.findAndHookMethod(
                Location::class.java, methodName,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam<*>) {
                        if (shouldSkip(param)) return
                        param.result = true
                    }
                }
            )
            log.d { "Hooked Location.$methodName()" }
        } catch (t: Throwable) {
            log.w(t) { "Failed to hook Location.$methodName()" }
        }
    }
}
