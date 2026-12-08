package com.navi.phantom.loader.hooks

import co.touchlab.kermit.Logger
import com.navi.phantom.loader.FlutterBridgeHook
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bypasses Talsec / freeRASP security checks at both the Flutter platform-channel
 * layer and the native Android Talsec SDK layer.
 *
 * 1. Registers prefix rewriters with [FlutterBridgeHook] for `talsec`, `free_rasp`, and
 *    `flutter_free_rasp` channels, rewriting threat payloads clean (root, hook/Xposed/Frida,
 *    debugger, emulator, tamper, malware, hidden-app, dev-mode, ADB, VPN, time-spoof)
 *    and converting hidden-app lists to empty arrays, while leaving `preventScreenshot` alone.
 * 2. Hooks `com.aheaditec.talsec_security.security.api.ThreatCallback` and `Talsec.start`
 *    directly to suppress callbacks that fire before Flutter channel handlers attach.
 */
object TalsecBypass {

    private val log = Logger.withTag("Phantom-Talsec")

    private const val TALSEC_CLASS = "com.aheaditec.talsec_security.security.api.Talsec"
    private const val THREAT_CALLBACK_CLASS =
        "com.aheaditec.talsec_security.security.api.ThreatCallback"
    private const val THREAT_LISTENER_CLASS =
        "com.aheaditec.talsec_security.security.api.ThreatListener"

    private val CHANNEL_PREFIXES = listOf("talsec", "free_rasp", "flutter_free_rasp")

    private val bridgeRegistered = AtomicBoolean(false)
    private val hookedCallbackClasses = Collections.synchronizedSet(mutableSetOf<Class<*>>())

    private val HIDDEN_APP_LIST_TOKENS = listOf(
        "hiddenapp", "hidden_app", "hidden-app",
        "suspiciousapp", "suspicious_app", "malwareapp", "malware_app"
    )

    private val THREAT_TOKENS = listOf(
        "root", "privileged",
        "hook", "xposed", "frida",
        "debug",
        "emulator", "simulator",
        "tamper", "appintegrity", "app_integrity", "signature",
        "malware", "untrustedinstallation", "unofficialstore", "unofficial_store",
        "hiddenapp", "hidden_app", "hidden-app",
        "devmode", "dev_mode", "dev-mode", "developermode", "developer_mode",
        "adb", "usbdebugging", "usb_debugging",
        "vpn", "systemvpn", "system_vpn",
        "timespoof", "time_spoof", "time-spoof", "timechange", "time_change"
    )

    @JvmStatic
    fun apply(classLoader: ClassLoader) {
        registerFlutterBridge()
        hookTalsecNativeSdk(classLoader)
    }

    private fun registerFlutterBridge() {
        if (!bridgeRegistered.compareAndSet(false, true)) return

        val rewriter = FlutterBridgeHook.ChannelResultRewriter { channelName, methodName, result ->
            rewritePayload(channelName, methodName, result)
        }
        for (prefix in CHANNEL_PREFIXES) {
            FlutterBridgeHook.registerPrefixRewriter(prefix, rewriter)
        }
        log.d { "Registered FlutterBridgeHook prefix rewriters for Talsec/freeRASP" }
    }

    private fun hookTalsecNativeSdk(cl: ClassLoader) {
        val threatCallbackClass = XposedHelpers.findClassIfExists(THREAT_CALLBACK_CLASS, cl)
        val talsecClass = XposedHelpers.findClassIfExists(TALSEC_CLASS, cl)
        val threatListenerClass = XposedHelpers.findClassIfExists(THREAT_LISTENER_CLASS, cl)

        if (threatCallbackClass == null && talsecClass == null && threatListenerClass == null) {
            log.d { "Talsec SDK classes not found, skipping native hooks" }
            return
        }

        if (threatCallbackClass != null) {
            hookThreatCallbackClass(threatCallbackClass)
        }

        if (threatListenerClass != null) {
            hookThreatListenerConstructors(threatListenerClass)
        }

        if (talsecClass != null) {
            hookTalsecStart(talsecClass, threatCallbackClass)
        }
    }

    private fun hookThreatCallbackClass(threatCallbackClass: Class<*>) {
        // Hook concrete methods if ThreatCallback is a class, and hook constructors to catch subclasses.
        if (!threatCallbackClass.isInterface) {
            suppressThreatMethods(threatCallbackClass)
            try {
                XposedBridge.hookAllConstructors(
                    threatCallbackClass,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam<*>) {
                            val instance = param.thisObject ?: return
                            suppressThreatMethods(instance.javaClass)
                        }
                    }
                )
                log.d { "Hooked ThreatCallback constructors" }
            } catch (t: Throwable) {
                log.w(t) { "Failed to hook ThreatCallback constructors" }
            }
        } else {
            log.d { "ThreatCallback is an interface; will hook implementations via Talsec.start/ThreatListener" }
        }
    }

    private fun hookThreatListenerConstructors(threatListenerClass: Class<*>) {
        try {
            XposedBridge.hookAllConstructors(
                threatListenerClass,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam<*>) {
                        for (arg in param.args) {
                            if (arg != null && !isSafeSystemType(arg.javaClass)) {
                                suppressThreatMethods(arg.javaClass)
                            }
                        }
                    }
                }
            )
            log.d { "Hooked ThreatListener constructors" }
        } catch (t: Throwable) {
            log.w(t) { "Failed to hook ThreatListener constructors" }
        }
    }

    private fun hookTalsecStart(talsecClass: Class<*>, threatCallbackClass: Class<*>?) {
        try {
            XposedBridge.hookAllMethods(
                talsecClass,
                "start",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam<*>) {
                        for (arg in param.args) {
                            if (arg == null) continue
                            if (threatCallbackClass != null && threatCallbackClass.isInstance(arg)) {
                                suppressThreatMethods(arg.javaClass)
                            } else if (!isSafeSystemType(arg.javaClass) && (
                                arg.javaClass.name.contains("talsec", ignoreCase = true) ||
                                    arg.javaClass.name.contains("freerasp", ignoreCase = true) ||
                                    arg.javaClass.name.contains("threat", ignoreCase = true)
                                )
                            ) {
                                suppressThreatMethods(arg.javaClass)
                            }
                        }
                        log.d { "Intercepted Talsec.start" }
                    }
                }
            )
            log.d { "Hooked Talsec.start" }
        } catch (t: Throwable) {
            log.w(t) { "Failed to hook Talsec.start" }
        }
    }

    private fun suppressThreatMethods(cls: Class<*>) {
        if (!hookedCallbackClasses.add(cls)) return

        for (method in cls.declaredMethods) {
            if (Modifier.isAbstract(method.modifiers)) continue
            val name = method.name
            if (isPreventScreenshot(name)) continue
            if (!isThreatCallbackMethod(name)) continue

            try {
                XposedBridge.hookMethod(
                    method,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam<*>) {
                            param.result = when (method.returnType) {
                                Boolean::class.javaPrimitiveType, Boolean::class.java -> false
                                List::class.java -> emptyList<Any>()
                                Array<Any>::class.java -> emptyArray<Any>()
                                else -> null
                            }
                        }
                    }
                )
            } catch (_: Throwable) {
            }
        }
        log.d { "Suppressed threat callback methods on ${cls.name}" }
    }

    private fun isThreatCallbackMethod(name: String): Boolean {
        val lower = name.lowercase()
        if (lower.startsWith("on") && lower.endsWith("detected")) return true
        return matchesThreatKey(name)
    }

    private fun isSafeSystemType(cls: Class<*>): Boolean {
        val name = cls.name
        return name.startsWith("android.") ||
            name.startsWith("java.") ||
            name.startsWith("kotlin.")
    }

    private fun isPreventScreenshot(key: String?): Boolean {
        if (key == null) return false
        return key.contains("preventScreenshot", ignoreCase = true) ||
            key.contains("prevent_screenshot", ignoreCase = true)
    }

    private fun isHiddenAppListKey(key: String?): Boolean {
        if (key == null) return false
        val normalized = key.lowercase().replace("-", "").replace("_", "")
        return HIDDEN_APP_LIST_TOKENS.any {
            normalized.contains(it.replace("-", "").replace("_", ""))
        }
    }

    private fun matchesThreatKey(key: String?): Boolean {
        if (key == null || isPreventScreenshot(key)) return false
        val normalized = key.lowercase().replace("-", "").replace("_", "")
        return THREAT_TOKENS.any {
            normalized.contains(it.replace("-", "").replace("_", ""))
        }
    }

    private fun rewritePayload(channelName: String, methodName: String?, result: Any?): Any? {
        if (result == null) return null
        if (isPreventScreenshot(methodName)) return result

        if (isHiddenAppListKey(methodName)) {
            return when (result) {
                is List<*> -> emptyList<Any>()
                is Array<*> -> emptyArray<Any>()
                is String -> "[]"
                else -> emptyList<Any>()
            }
        }

        if (result is Boolean && result && matchesThreatKey(methodName)) {
            log.d { "Cleaned Talsec boolean for $channelName#$methodName -> false" }
            return false
        }

        val cleaned = cleanValue(result)
        if (cleaned !== result) {
            val op = if (methodName != null) "$channelName#$methodName" else channelName
            log.d { "Cleaned Talsec payload for $op" }
        }
        return cleaned
    }

    private fun cleanValue(value: Any?): Any? {
        return when (value) {
            is Map<*, *> -> cleanMap(value)
            is List<*> -> cleanList(value)
            is Array<*> -> cleanArray(value)
            is String -> cleanString(value)
            else -> value
        }
    }

    private fun cleanMap(map: Map<*, *>): Map<*, *> {
        var changed = false
        val copy = HashMap<Any?, Any?>(map.size)
        for ((k, v) in map) {
            val keyStr = k as? String
            if (isPreventScreenshot(keyStr)) {
                copy[k] = v
                continue
            }
            if (isHiddenAppListKey(keyStr)) {
                val empty = when (v) {
                    is Array<*> -> emptyArray<Any>()
                    is String -> "[]"
                    else -> emptyList<Any>()
                }
                if (v != empty) changed = true
                copy[k] = empty
                continue
            }
            if (matchesThreatKey(keyStr)) {
                val cleanVal = when (v) {
                    is Boolean -> false
                    is List<*> -> emptyList<Any>()
                    is Array<*> -> emptyArray<Any>()
                    is Number -> 0
                    is Map<*, *> -> cleanMap(v)
                    else -> v
                }
                if (cleanVal !== v && cleanVal != v) changed = true
                copy[k] = cleanVal
                continue
            }
            val nested = cleanValue(v)
            if (nested !== v) changed = true
            copy[k] = nested
        }
        return if (changed) copy else map
    }

    private fun cleanList(list: List<*>): List<*> {
        var changed = false
        val out = ArrayList<Any?>(list.size)
        for (item in list) {
            if (item is String && matchesThreatKey(item) && !isPreventScreenshot(item)) {
                changed = true
                continue
            }
            val cleaned = cleanValue(item)
            if (cleaned !== item) changed = true
            out.add(cleaned)
        }
        return if (changed) out else list
    }

    private fun cleanArray(array: Array<*>): Any {
        var changed = false
        val out = ArrayList<Any?>(array.size)
        for (item in array) {
            if (item is String && matchesThreatKey(item) && !isPreventScreenshot(item)) {
                changed = true
                continue
            }
            val cleaned = cleanValue(item)
            if (cleaned !== item) changed = true
            out.add(cleaned)
        }
        return if (changed) out.toTypedArray() else array
    }

    private fun cleanString(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.startsWith("{")) {
            return try {
                val obj = JSONObject(trimmed)
                if (cleanJsonObject(obj)) obj.toString() else raw
            } catch (_: Throwable) {
                raw
            }
        }
        if (trimmed.startsWith("[")) {
            return try {
                val arr = JSONArray(trimmed)
                val cleaned = cleanJsonArray(arr)
                if (cleaned != null) cleaned.toString() else raw
            } catch (_: Throwable) {
                raw
            }
        }
        if (!isPreventScreenshot(trimmed) && matchesThreatKey(trimmed)) {
            return ""
        }
        return raw
    }

    private fun cleanJsonObject(obj: JSONObject): Boolean {
        var changed = false
        val keys = obj.keys().asSequence().toList()
        for (k in keys) {
            if (isPreventScreenshot(k)) continue
            val v = obj.opt(k)
            if (isHiddenAppListKey(k)) {
                obj.put(k, JSONArray())
                changed = true
                continue
            }
            if (matchesThreatKey(k)) {
                when (v) {
                    is Boolean -> if (v) { obj.put(k, false); changed = true }
                    is JSONArray -> if (v.length() > 0) { obj.put(k, JSONArray()); changed = true }
                    is Number -> if (v.toInt() != 0) { obj.put(k, 0); changed = true }
                    is JSONObject -> if (cleanJsonObject(v)) changed = true
                }
                continue
            }
            when (v) {
                is JSONObject -> if (cleanJsonObject(v)) changed = true
                is JSONArray -> {
                    val cleaned = cleanJsonArray(v)
                    if (cleaned != null) {
                        obj.put(k, cleaned)
                        changed = true
                    }
                }
            }
        }
        return changed
    }

    private fun cleanJsonArray(arr: JSONArray): JSONArray? {
        var changed = false
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            when (val v = arr.opt(i)) {
                is String -> {
                    if (matchesThreatKey(v) && !isPreventScreenshot(v)) {
                        changed = true
                    } else {
                        out.put(v)
                    }
                }
                is JSONObject -> {
                    if (cleanJsonObject(v)) changed = true
                    out.put(v)
                }
                is JSONArray -> {
                    val nested = cleanJsonArray(v)
                    if (nested != null) {
                        changed = true
                        out.put(nested)
                    } else {
                        out.put(v)
                    }
                }
                else -> out.put(v)
            }
        }
        return if (changed) out else null
    }
}
