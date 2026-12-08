package com.navi.phantom.loader

import android.location.Location
import android.os.Build
import co.touchlab.kermit.Logger
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.WeakHashMap

/**
 * Hooks Flutter's platform channel registration APIs (`MethodChannel`, `BasicMessageChannel`,
 * and `EventChannel`) to intercept location responses and streams before they reach Dart.
 *
 * Channel names are captured dynamically at channel construction/registration time rather than
 * hardcoded, so obfuscated or custom channel names are handled transparently.
 *
 * For each registered handler:
 * 1. The handler is wrapped in a dynamic proxy.
 * 2. Incoming calls/subscriptions are forwarded to the original native handler.
 * 3. Outgoing results (`MethodChannel.Result.success`, `BasicMessageChannel.Reply.reply`,
 *    and `EventChannel.EventSink.success`) are rewritten with spoofed location data when
 *    spoofing is active.
 */
object FlutterBridgeHook {

    private val log = Logger.withTag("Phantom-FlutterBridge")

    private const val METHOD_CHANNEL = "io.flutter.plugin.common.MethodChannel"
    private const val METHOD_CALL_HANDLER = "io.flutter.plugin.common.MethodChannel\$MethodCallHandler"
    private const val METHOD_RESULT = "io.flutter.plugin.common.MethodChannel\$Result"

    private const val BASIC_MESSAGE_CHANNEL = "io.flutter.plugin.common.BasicMessageChannel"
    private const val MESSAGE_HANDLER = "io.flutter.plugin.common.BasicMessageChannel\$MessageHandler"
    private const val MESSAGE_REPLY = "io.flutter.plugin.common.BasicMessageChannel\$Reply"

    private const val EVENT_CHANNEL = "io.flutter.plugin.common.EventChannel"
    private const val STREAM_HANDLER = "io.flutter.plugin.common.EventChannel\$StreamHandler"
    private const val EVENT_SINK = "io.flutter.plugin.common.EventChannel\$EventSink"

    fun interface ChannelResultRewriter {
        fun rewrite(channelName: String, methodName: String?, result: Any?): Any?
    }

    /** Maps channel instances to their registered channel name (captured from constructors). */
    private val channelNames: MutableMap<Any, String> = Collections.synchronizedMap(WeakHashMap())

    /** Custom result rewriters keyed by channel name prefix (matched case-insensitively). */
    private val prefixRewriters: MutableList<Pair<String, ChannelResultRewriter>> =
        Collections.synchronizedList(mutableListOf())

    @JvmStatic
    fun registerPrefixRewriter(prefix: String, rewriter: ChannelResultRewriter) {
        prefixRewriters.add(prefix to rewriter)
        log.d { "Registered prefix rewriter for '$prefix'" }
    }

    private val LAT_KEYS = setOf("latitude", "lat")
    private val LNG_KEYS = setOf("longitude", "lng", "lon", "long")
    private val ALT_KEYS = setOf("altitude", "alt")
    private val ACCURACY_KEYS = setOf("accuracy", "horizontalAccuracy", "horizontal_accuracy")
    private val ALT_ACCURACY_KEYS = setOf(
        "altitude_accuracy", "altitudeAccuracy", "vertical_accuracy", "verticalAccuracy"
    )
    private val SPEED_KEYS = setOf("speed")
    private val SPEED_ACCURACY_KEYS = setOf(
        "speed_accuracy", "speedAccuracy", "speedAccuracyMetersPerSecond"
    )
    private val BEARING_KEYS = setOf("bearing", "heading")
    private val BEARING_ACCURACY_KEYS = setOf(
        "heading_accuracy", "headingAccuracy", "bearing_accuracy", "bearingAccuracy"
    )
    private val TIME_KEYS = setOf("timestamp", "time")
    private val ELAPSED_NANOS_KEYS = setOf("elapsedRealtimeNanos", "elapsed_realtime_nanos")
    private val SATELLITE_KEYS = setOf("satelliteNumber", "satellites")
    private val PROVIDER_KEYS = setOf("provider")
    private val MOCK_KEYS = setOf(
        "is_mocked", "isMocked", "mock", "isMock", "mocked", "isFromMockProvider"
    )

    @JvmStatic
    fun apply(classLoader: ClassLoader) {
        val methodChannelClass = XposedHelpers.findClassIfExists(METHOD_CHANNEL, classLoader)
        val basicChannelClass = XposedHelpers.findClassIfExists(BASIC_MESSAGE_CHANNEL, classLoader)
        val eventChannelClass = XposedHelpers.findClassIfExists(EVENT_CHANNEL, classLoader)

        if (methodChannelClass == null && basicChannelClass == null && eventChannelClass == null) {
            log.d { "Flutter embedding classes not found, skipping" }
            return
        }

        log.d { "Flutter embedding classes found, applying bridge hooks" }

        if (methodChannelClass != null) {
            hookChannelConstructors(methodChannelClass, "MethodChannel")
            hookMethodChannelSetHandler(methodChannelClass, classLoader)
            hookMethodChannelInvokeMethod(methodChannelClass)
        }

        if (basicChannelClass != null) {
            hookChannelConstructors(basicChannelClass, "BasicMessageChannel")
            hookBasicMessageChannelSetHandler(basicChannelClass, classLoader)
            hookBasicMessageChannelSend(basicChannelClass)
        }

        if (eventChannelClass != null) {
            hookChannelConstructors(eventChannelClass, "EventChannel")
            hookEventChannelSetHandler(eventChannelClass, classLoader)
        }
    }

    /**
     * Captures the channel name passed to the channel constructor at registration time.
     * MethodChannel, BasicMessageChannel, and EventChannel all take `(BinaryMessenger, String name, ...)`.
     */
    private fun hookChannelConstructors(channelClass: Class<*>, label: String) {
        try {
            XposedBridge.hookAllConstructors(
                channelClass,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam<*>) {
                        val instance = param.thisObject ?: return
                        val name = (param.args.getOrNull(1) as? String)
                            ?: (param.args.firstOrNull { it is String } as? String)
                            ?: return
                        channelNames[instance] = name
                    }
                }
            )
            log.d { "Hooked $label constructors" }
        } catch (t: Throwable) {
            log.w(t) { "Failed to hook $label constructors" }
        }
    }

    private fun getChannelName(channel: Any?): String {
        if (channel == null) return "unknown"
        channelNames[channel]?.let { return it }
        return try {
            val fieldName = XposedHelpers.getObjectField(channel, "name") as? String
            if (fieldName != null) {
                channelNames[channel] = fieldName
                fieldName
            } else {
                "unknown"
            }
        } catch (_: Throwable) {
            "unknown"
        }
    }

    private fun hookMethodChannelSetHandler(methodChannelClass: Class<*>, cl: ClassLoader) {
        val handlerClass = XposedHelpers.findClassIfExists(METHOD_CALL_HANDLER, cl) ?: return
        val resultClass = XposedHelpers.findClassIfExists(METHOD_RESULT, cl) ?: return

        try {
            XposedBridge.hookAllMethods(
                methodChannelClass,
                "setMethodCallHandler",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam<*>) {
                        val originalHandler = param.args.firstOrNull() ?: return
                        if (isWrappedHandler(originalHandler)) return

                        val channelName = getChannelName(param.thisObject)
                        val proxy = Proxy.newProxyInstance(
                            cl,
                            arrayOf(handlerClass),
                            MethodCallHandlerProxy(channelName, originalHandler, resultClass, cl)
                        )
                        param.args[0] = proxy
                        log.d { "Wrapped MethodChannel handler for channel: $channelName" }
                    }
                }
            )
            log.d { "Hooked MethodChannel.setMethodCallHandler" }
        } catch (t: Throwable) {
            log.w(t) { "Failed to hook MethodChannel.setMethodCallHandler" }
        }
    }

    private fun hookBasicMessageChannelSetHandler(basicChannelClass: Class<*>, cl: ClassLoader) {
        val handlerClass = XposedHelpers.findClassIfExists(MESSAGE_HANDLER, cl) ?: return
        val replyClass = XposedHelpers.findClassIfExists(MESSAGE_REPLY, cl) ?: return

        try {
            XposedBridge.hookAllMethods(
                basicChannelClass,
                "setMessageHandler",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam<*>) {
                        val originalHandler = param.args.firstOrNull() ?: return
                        if (isWrappedHandler(originalHandler)) return

                        val channelName = getChannelName(param.thisObject)
                        val proxy = Proxy.newProxyInstance(
                            cl,
                            arrayOf(handlerClass),
                            MessageHandlerProxy(channelName, originalHandler, replyClass, cl)
                        )
                        param.args[0] = proxy
                        log.d { "Wrapped BasicMessageChannel handler for channel: $channelName" }
                    }
                }
            )
            log.d { "Hooked BasicMessageChannel.setMessageHandler" }
        } catch (t: Throwable) {
            log.w(t) { "Failed to hook BasicMessageChannel.setMessageHandler" }
        }
    }

    private fun hookEventChannelSetHandler(eventChannelClass: Class<*>, cl: ClassLoader) {
        val streamHandlerClass = XposedHelpers.findClassIfExists(STREAM_HANDLER, cl) ?: return
        val eventSinkClass = XposedHelpers.findClassIfExists(EVENT_SINK, cl) ?: return

        try {
            XposedBridge.hookAllMethods(
                eventChannelClass,
                "setStreamHandler",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam<*>) {
                        val originalHandler = param.args.firstOrNull() ?: return
                        if (isWrappedHandler(originalHandler)) return

                        val channelName = getChannelName(param.thisObject)
                        val proxy = Proxy.newProxyInstance(
                            cl,
                            arrayOf(streamHandlerClass),
                            StreamHandlerProxy(channelName, originalHandler, eventSinkClass, cl)
                        )
                        param.args[0] = proxy
                        log.d { "Wrapped EventChannel stream handler for channel: $channelName" }
                    }
                }
            )
            log.d { "Hooked EventChannel.setStreamHandler" }
        } catch (t: Throwable) {
            log.w(t) { "Failed to hook EventChannel.setStreamHandler" }
        }
    }

    private fun hookMethodChannelInvokeMethod(methodChannelClass: Class<*>) {
        try {
            XposedBridge.hookAllMethods(
                methodChannelClass,
                "invokeMethod",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam<*>) {
                        if (prefixRewriters.isEmpty()) return
                        val channelName = getChannelName(param.thisObject)
                        val methodName = param.args.getOrNull(0) as? String
                        if (param.args.size >= 2 && param.args[1] != null) {
                            param.args[1] = applyPrefixRewriters(channelName, methodName, param.args[1])
                        }
                    }
                }
            )
            log.d { "Hooked MethodChannel.invokeMethod" }
        } catch (t: Throwable) {
            log.w(t) { "Failed to hook MethodChannel.invokeMethod" }
        }
    }

    private fun hookBasicMessageChannelSend(basicChannelClass: Class<*>) {
        try {
            XposedBridge.hookAllMethods(
                basicChannelClass,
                "send",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam<*>) {
                        if (prefixRewriters.isEmpty()) return
                        val channelName = getChannelName(param.thisObject)
                        if (param.args.isNotEmpty() && param.args[0] != null) {
                            param.args[0] = applyPrefixRewriters(channelName, null, param.args[0])
                        }
                    }
                }
            )
            log.d { "Hooked BasicMessageChannel.send" }
        } catch (t: Throwable) {
            log.w(t) { "Failed to hook BasicMessageChannel.send" }
        }
    }

    private fun applyPrefixRewriters(channelName: String, methodName: String?, value: Any?): Any? {
        var current = value
        val snapshot = synchronized(prefixRewriters) { prefixRewriters.toList() }
        for ((prefix, rewriter) in snapshot) {
            if (channelName.startsWith(prefix, ignoreCase = true)) {
                current = rewriter.rewrite(channelName, methodName, current)
            }
        }
        return current
    }

    private fun isWrappedHandler(handler: Any): Boolean {
        if (!Proxy.isProxyClass(handler.javaClass)) return false
        val invocationHandler = Proxy.getInvocationHandler(handler)
        return invocationHandler is MethodCallHandlerProxy ||
            invocationHandler is MessageHandlerProxy ||
            invocationHandler is StreamHandlerProxy
    }

    private class MethodCallHandlerProxy(
        private val channelName: String,
        private val originalHandler: Any,
        private val resultClass: Class<*>,
        private val cl: ClassLoader
    ) : InvocationHandler {
        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            handleObjectMethod(originalHandler, method, args)?.let { return it }

            if (method.name == "onMethodCall" && args != null && args.size >= 2) {
                val call = args[0]
                val originalResult = args[1]
                if (originalResult != null) {
                    val callMethodName = try {
                        XposedHelpers.getObjectField(call, "method") as? String
                    } catch (_: Throwable) {
                        null
                    }
                    val wrappedResult = Proxy.newProxyInstance(
                        cl,
                        arrayOf(resultClass),
                        MethodResultProxy(channelName, callMethodName, originalResult)
                    )
                    return invokeTarget(method, originalHandler, arrayOf(call, wrappedResult))
                }
            }
            return invokeTarget(method, originalHandler, args)
        }
    }

    private class MethodResultProxy(
        private val channelName: String,
        private val callMethodName: String?,
        private val originalResult: Any
    ) : InvocationHandler {
        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            handleObjectMethod(originalResult, method, args)?.let { return it }

            if (method.name == "success" && args != null && args.isNotEmpty()) {
                val rewritten = rewriteResult(args[0], channelName, callMethodName)
                return invokeTarget(method, originalResult, arrayOf(rewritten))
            }
            return invokeTarget(method, originalResult, args)
        }
    }

    private class MessageHandlerProxy(
        private val channelName: String,
        private val originalHandler: Any,
        private val replyClass: Class<*>,
        private val cl: ClassLoader
    ) : InvocationHandler {
        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            handleObjectMethod(originalHandler, method, args)?.let { return it }

            if (method.name == "onMessage" && args != null && args.size >= 2) {
                val message = args[0]
                val originalReply = args[1]
                if (originalReply != null) {
                    val wrappedReply = Proxy.newProxyInstance(
                        cl,
                        arrayOf(replyClass),
                        MessageReplyProxy(channelName, originalReply)
                    )
                    return invokeTarget(method, originalHandler, arrayOf(message, wrappedReply))
                }
            }
            return invokeTarget(method, originalHandler, args)
        }
    }

    private class MessageReplyProxy(
        private val channelName: String,
        private val originalReply: Any
    ) : InvocationHandler {
        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            handleObjectMethod(originalReply, method, args)?.let { return it }

            if (method.name == "reply" && args != null && args.isNotEmpty()) {
                val rewritten = rewriteResult(args[0], channelName, null)
                return invokeTarget(method, originalReply, arrayOf(rewritten))
            }
            return invokeTarget(method, originalReply, args)
        }
    }

    private class StreamHandlerProxy(
        private val channelName: String,
        private val originalHandler: Any,
        private val eventSinkClass: Class<*>,
        private val cl: ClassLoader
    ) : InvocationHandler {
        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            handleObjectMethod(originalHandler, method, args)?.let { return it }

            if (method.name == "onListen" && args != null && args.size >= 2) {
                val arguments = args[0]
                val originalSink = args[1]
                if (originalSink != null) {
                    val wrappedSink = Proxy.newProxyInstance(
                        cl,
                        arrayOf(eventSinkClass),
                        EventSinkProxy(channelName, originalSink)
                    )
                    return invokeTarget(method, originalHandler, arrayOf(arguments, wrappedSink))
                }
            }
            return invokeTarget(method, originalHandler, args)
        }
    }

    private class EventSinkProxy(
        private val channelName: String,
        private val originalSink: Any
    ) : InvocationHandler {
        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            handleObjectMethod(originalSink, method, args)?.let { return it }

            if (method.name == "success" && args != null && args.isNotEmpty()) {
                val rewritten = rewriteResult(args[0], channelName, "onListen")
                return invokeTarget(method, originalSink, arrayOf(rewritten))
            }
            return invokeTarget(method, originalSink, args)
        }
    }

    private fun handleObjectMethod(target: Any, method: Method, args: Array<out Any?>?): Any? {
        return when (method.name) {
            "toString" -> if (args.isNullOrEmpty()) target.toString() else null
            "hashCode" -> if (args.isNullOrEmpty()) target.hashCode() else null
            "equals" -> if (args != null && args.size == 1) target == args[0] else null
            else -> null
        }
    }

    private fun invokeTarget(method: Method, target: Any, args: Array<out Any?>?): Any? {
        return try {
            if (args == null) {
                method.invoke(target)
            } else {
                method.invoke(target, *args)
            }
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private fun rewriteResult(result: Any?, channelName: String, methodName: String?): Any? {
        if (result == null) return null

        var current: Any? = applyPrefixRewriters(channelName, methodName, result)

        val fake = LocationHelper.createFakeLocation() ?: return current

        if (current is Boolean && current && methodName != null &&
            methodName.contains("mock", ignoreCase = true)
        ) {
            log.d { "Rewrote mock check result for $channelName#$methodName -> false" }
            return false
        }

        val rewritten = rewriteValue(current, fake)
        if (rewritten !== current) {
            log.d {
                val op = if (methodName != null) "$channelName#$methodName" else channelName
                "Rewrote Flutter bridge result for $op"
            }
        }
        return rewritten
    }

    private fun rewriteValue(value: Any?, fake: Location): Any? {
        return when (value) {
            is Location -> fake
            is Map<*, *> -> rewriteMap(value, fake)
            is List<*> -> rewriteList(value, fake)
            is String -> rewriteJsonString(value, fake)
            else -> value
        }
    }

    private fun getVerticalAccuracy(fake: Location): Double =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && fake.hasVerticalAccuracy()) {
            fake.verticalAccuracyMeters.toDouble()
        } else {
            15.0
        }

    private fun getSpeedAccuracy(fake: Location): Double =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && fake.hasSpeedAccuracy()) {
            fake.speedAccuracyMetersPerSecond.toDouble()
        } else {
            0.5
        }

    private fun getBearingAccuracy(fake: Location): Double =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && fake.hasBearingAccuracy()) {
            fake.bearingAccuracyDegrees.toDouble()
        } else {
            10.0
        }

    private fun getSatellites(fake: Location): Int =
        fake.extras?.getInt("satellites", 10) ?: 10

    private fun rewriteMap(map: Map<*, *>, fake: Location): Map<*, *> {
        val keys = map.keys.mapNotNull { it as? String }
        val hasLat = keys.any { it in LAT_KEYS }
        val hasLng = keys.any { it in LNG_KEYS }

        if (hasLat && hasLng) {
            val copy = HashMap<Any?, Any?>(map.size)
            for ((k, v) in map) {
                val keyStr = k as? String
                copy[k] = when (keyStr) {
                    in LAT_KEYS -> fake.latitude
                    in LNG_KEYS -> fake.longitude
                    in ALT_KEYS -> fake.altitude
                    in ACCURACY_KEYS -> fake.accuracy.toDouble()
                    in ALT_ACCURACY_KEYS -> getVerticalAccuracy(fake)
                    in SPEED_KEYS -> fake.speed.toDouble()
                    in SPEED_ACCURACY_KEYS -> getSpeedAccuracy(fake)
                    in BEARING_KEYS -> fake.bearing.toDouble()
                    in BEARING_ACCURACY_KEYS -> getBearingAccuracy(fake)
                    in TIME_KEYS -> if (v is Long) fake.time else fake.time.toDouble()
                    in ELAPSED_NANOS_KEYS -> fake.elapsedRealtimeNanos
                    in SATELLITE_KEYS -> getSatellites(fake)
                    in PROVIDER_KEYS -> "gps"
                    in MOCK_KEYS -> false
                    else -> rewriteValue(v, fake)
                }
            }
            return copy
        }

        // Recurse into nested maps/lists (e.g. {"location": {"latitude": ..., "longitude": ...}})
        var changed = false
        val copy = HashMap<Any?, Any?>(map.size)
        for ((k, v) in map) {
            val newV = rewriteValue(v, fake)
            if (newV !== v) changed = true
            copy[k] = newV
        }
        return if (changed) copy else map
    }

    private fun rewriteList(list: List<*>, fake: Location): List<*> {
        var changed = false
        val copy = ArrayList<Any?>(list.size)
        for (item in list) {
            val newItem = rewriteValue(item, fake)
            if (newItem !== item) changed = true
            copy.add(newItem)
        }
        return if (changed) copy else list
    }

    private fun rewriteJsonString(raw: String, fake: Location): String {
        val trimmed = raw.trim()
        if (!(trimmed.startsWith("{") || trimmed.startsWith("["))) return raw
        if (!trimmed.contains("lat", ignoreCase = true)) return raw

        return try {
            if (trimmed.startsWith("{")) {
                val obj = JSONObject(trimmed)
                if (rewriteJsonObject(obj, fake)) obj.toString() else raw
            } else {
                val arr = JSONArray(trimmed)
                if (rewriteJsonArray(arr, fake)) arr.toString() else raw
            }
        } catch (_: Throwable) {
            raw
        }
    }

    private fun rewriteJsonObject(obj: JSONObject, fake: Location): Boolean {
        val keys = obj.keys().asSequence().toList()
        val hasLat = keys.any { it in LAT_KEYS }
        val hasLng = keys.any { it in LNG_KEYS }

        var changed = false
        if (hasLat && hasLng) {
            for (k in keys) {
                when (k) {
                    in LAT_KEYS -> { obj.put(k, fake.latitude); changed = true }
                    in LNG_KEYS -> { obj.put(k, fake.longitude); changed = true }
                    in ALT_KEYS -> { obj.put(k, fake.altitude); changed = true }
                    in ACCURACY_KEYS -> { obj.put(k, fake.accuracy.toDouble()); changed = true }
                    in ALT_ACCURACY_KEYS -> { obj.put(k, getVerticalAccuracy(fake)); changed = true }
                    in SPEED_KEYS -> { obj.put(k, fake.speed.toDouble()); changed = true }
                    in SPEED_ACCURACY_KEYS -> { obj.put(k, getSpeedAccuracy(fake)); changed = true }
                    in BEARING_KEYS -> { obj.put(k, fake.bearing.toDouble()); changed = true }
                    in BEARING_ACCURACY_KEYS -> { obj.put(k, getBearingAccuracy(fake)); changed = true }
                    in TIME_KEYS -> { obj.put(k, fake.time); changed = true }
                    in ELAPSED_NANOS_KEYS -> { obj.put(k, fake.elapsedRealtimeNanos); changed = true }
                    in SATELLITE_KEYS -> { obj.put(k, getSatellites(fake)); changed = true }
                    in PROVIDER_KEYS -> { obj.put(k, "gps"); changed = true }
                    in MOCK_KEYS -> { obj.put(k, false); changed = true }
                }
            }
        } else {
            for (k in keys) {
                when (val v = obj.opt(k)) {
                    is JSONObject -> if (rewriteJsonObject(v, fake)) changed = true
                    is JSONArray -> if (rewriteJsonArray(v, fake)) changed = true
                }
            }
        }
        return changed
    }

    private fun rewriteJsonArray(arr: JSONArray, fake: Location): Boolean {
        var changed = false
        for (i in 0 until arr.length()) {
            when (val v = arr.opt(i)) {
                is JSONObject -> if (rewriteJsonObject(v, fake)) changed = true
                is JSONArray -> if (rewriteJsonArray(v, fake)) changed = true
            }
        }
        return changed
    }
}
