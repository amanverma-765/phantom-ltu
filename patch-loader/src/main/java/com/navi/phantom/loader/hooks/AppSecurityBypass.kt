package com.navi.phantom.loader.hooks

import android.content.Context
import android.content.pm.Signature
import android.util.Base64
import co.touchlab.kermit.Logger
import com.navi.phantom.loader.FlutterBridgeHook
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.FilterOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Collections
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bypasses `app_security` checks and sanitizes outgoing `SecurityActivityService` payloads:
 *
 * 1. Registers a [FlutterBridgeHook] prefix rewriter on `app_security`:
 *    - Cert hash -> original APK certificate digest (format-preserving)
 *    - Bundle ID -> real package name
 *    - Install source -> `com.android.vending`
 *    - Developer options -> `false`
 *    - Device binding -> stable synthetic ID persisted in `SharedPreferences`
 * 2. Hooks outgoing HTTP requests to `SecurityActivityService` (OkHttp3 and `HttpURLConnection`)
 *    and rewrites `tampered`, `rooted`, `hooked`, and `emulator` to `false`.
 */
object AppSecurityBypass {

    private val log = Logger.withTag("Phantom-AppSecurity")

    private const val PREFS_NAME = "phantom_app_security"
    private const val PREF_DEVICE_BINDING_ID = "device_binding_id"
    private const val PLAY_STORE_INSTALLER = "com.android.vending"
    private const val SECURITY_ACTIVITY_ENDPOINT = "SecurityActivityService"

    private val bridgeRegistered = AtomicBoolean(false)
    private val httpUrlHooked = AtomicBoolean(false)
    private val wrappedStreams: MutableSet<OutputStream> = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap())
    )

    private val CERT_HASH_KEYS = setOf(
        "certHash", "cert_hash", "certificateHash", "certificate_hash",
        "signatureHash", "signature_hash", "appSignature", "app_signature",
        "signingHash", "signing_hash", "sha256"
    )
    private val BUNDLE_ID_KEYS = setOf(
        "bundleId", "bundle_id", "packageName", "package_name",
        "appId", "app_id", "applicationId", "application_id"
    )
    private val INSTALL_SOURCE_KEYS = setOf(
        "installSource", "install_source", "installer",
        "installerPackage", "installer_package",
        "installerPackageName", "installer_package_name"
    )
    private val DEV_OPTIONS_KEYS = setOf(
        "developerOptions", "developer_options", "devOptions", "dev_options",
        "isDeveloperMode", "is_developer_mode", "developerMode", "developer_mode",
        "devMode", "dev_mode", "adbEnabled", "adb_enabled"
    )
    private val DEVICE_BINDING_KEYS = setOf(
        "deviceId", "device_id", "deviceBinding", "device_binding",
        "bindingId", "binding_id", "deviceFingerprint", "device_fingerprint"
    )
    private val SECURITY_FLAG_KEYS = setOf(
        "tampered", "isTampered", "is_tampered",
        "rooted", "isRooted", "is_rooted",
        "hooked", "isHooked", "is_hooked",
        "emulator", "isEmulator", "is_emulator"
    )
    private val OUTGOING_BODY_KEYS = setOf("tampered", "rooted", "hooked", "emulator")

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var originalCertBytes: ByteArray? = null

    @JvmStatic
    fun apply(context: Context, classLoader: ClassLoader, originalSignature: String?) {
        appContext = context.applicationContext ?: context
        originalCertBytes = parseOriginalCertBytes(originalSignature)

        registerFlutterBridge()
        hookOkHttp(classLoader)
        hookHttpUrlConnection()
    }

    private fun parseOriginalCertBytes(originalSignature: String?): ByteArray? {
        if (originalSignature.isNullOrEmpty()) return null
        return try {
            Signature(originalSignature).toByteArray()
        } catch (_: Throwable) {
            null
        }
    }

    private fun getOrCreateDeviceBindingId(): String {
        val ctx = appContext ?: return "00000000-0000-4000-8000-000000000000"
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(PREF_DEVICE_BINDING_ID, null)
        if (!existing.isNullOrEmpty()) return existing

        val generated = UUID.randomUUID().toString()
        prefs.edit().putString(PREF_DEVICE_BINDING_ID, generated).apply()
        log.d { "Persisted stable synthetic device binding ID" }
        return generated
    }

    private fun computeOriginalCertHash(sampleValue: String?): String? {
        val certBytes = originalCertBytes ?: return null
        val sample = sampleValue?.trim().orEmpty()

        val useSha1 = sample.replace(":", "").length == 40 ||
            (sample.length in 27..29 && sample.endsWith("="))
        val algo = if (useSha1) "SHA-1" else "SHA-256"
        val digest = MessageDigest.getInstance(algo).digest(certBytes)

        return when {
            sample.contains(":") -> {
                val upper = sample.any { it in 'A'..'F' }
                digest.joinToString(":") {
                    if (upper) "%02X".format(it) else "%02x".format(it)
                }
            }
            sample.endsWith("=") || sample.contains("/") || sample.contains("+") -> {
                Base64.encodeToString(digest, Base64.NO_WRAP)
            }
            else -> {
                val upper = sample.isNotEmpty() && sample.any { it in 'A'..'F' }
                digest.joinToString("") {
                    if (upper) "%02X".format(it) else "%02x".format(it)
                }
            }
        }
    }

    private fun registerFlutterBridge() {
        if (!bridgeRegistered.compareAndSet(false, true)) return

        FlutterBridgeHook.registerPrefixRewriter("app_security") { channelName, methodName, result ->
            rewriteBridgeResult(channelName, methodName, result)
        }
        log.d { "Registered FlutterBridgeHook prefix rewriter for 'app_security'" }
    }

    private fun rewriteBridgeResult(channelName: String, methodName: String?, result: Any?): Any? {
        if (result == null) return null

        val realPkg = appContext?.packageName
        if (methodName != null) {
            when {
                methodName in CERT_HASH_KEYS -> {
                    computeOriginalCertHash(result as? String)?.let { return it }
                }
                methodName in BUNDLE_ID_KEYS && realPkg != null -> return realPkg
                methodName in INSTALL_SOURCE_KEYS -> return PLAY_STORE_INSTALLER
                methodName in DEV_OPTIONS_KEYS && result is Boolean -> return false
                methodName in DEVICE_BINDING_KEYS && result is String -> return getOrCreateDeviceBindingId()
                methodName in SECURITY_FLAG_KEYS && result is Boolean -> return false
            }
        }

        val rewritten = rewriteValue(result)
        if (rewritten !== result) {
            val op = if (methodName != null) "$channelName#$methodName" else channelName
            log.d { "Rewrote app_security payload for $op" }
        }
        return rewritten
    }

    private fun rewriteValue(value: Any?): Any? {
        return when (value) {
            is Map<*, *> -> rewriteMap(value)
            is List<*> -> rewriteList(value)
            is String -> rewriteJsonString(value)
            else -> value
        }
    }

    private fun rewriteMap(map: Map<*, *>): Map<*, *> {
        var changed = false
        val copy = HashMap<Any?, Any?>(map.size)
        val realPkg = appContext?.packageName

        for ((k, v) in map) {
            val key = k as? String
            val newVal: Any? = when {
                key in CERT_HASH_KEYS -> computeOriginalCertHash(v as? String) ?: v
                key in BUNDLE_ID_KEYS && realPkg != null -> realPkg
                key in INSTALL_SOURCE_KEYS -> PLAY_STORE_INSTALLER
                key in DEV_OPTIONS_KEYS && v is Boolean -> false
                key in DEVICE_BINDING_KEYS && v is String -> getOrCreateDeviceBindingId()
                key in SECURITY_FLAG_KEYS && v is Boolean -> false
                else -> rewriteValue(v)
            }
            if (newVal !== v && newVal != v) changed = true
            copy[k] = newVal
        }
        return if (changed) copy else map
    }

    private fun rewriteList(list: List<*>): List<*> {
        var changed = false
        val copy = ArrayList<Any?>(list.size)
        for (item in list) {
            val newItem = rewriteValue(item)
            if (newItem !== item) changed = true
            copy.add(newItem)
        }
        return if (changed) copy else list
    }

    private fun rewriteJsonString(raw: String): String {
        val trimmed = raw.trim()
        if (!(trimmed.startsWith("{") || trimmed.startsWith("["))) return raw

        return try {
            if (trimmed.startsWith("{")) {
                val obj = JSONObject(trimmed)
                if (rewriteJsonObject(obj, bridgeMode = true)) obj.toString() else raw
            } else {
                val arr = JSONArray(trimmed)
                if (rewriteJsonArray(arr, bridgeMode = true)) arr.toString() else raw
            }
        } catch (_: Throwable) {
            raw
        }
    }

    private fun rewriteJsonObject(obj: JSONObject, bridgeMode: Boolean): Boolean {
        var changed = false
        val realPkg = appContext?.packageName
        val keys = obj.keys().asSequence().toList()

        for (k in keys) {
            val v = obj.opt(k)
            if (bridgeMode) {
                when {
                    k in CERT_HASH_KEYS -> {
                        val hash = computeOriginalCertHash(v as? String)
                        if (hash != null && hash != v) {
                            obj.put(k, hash)
                            changed = true
                        }
                        continue
                    }
                    k in BUNDLE_ID_KEYS && realPkg != null -> {
                        if (v != realPkg) { obj.put(k, realPkg); changed = true }
                        continue
                    }
                    k in INSTALL_SOURCE_KEYS -> {
                        if (v != PLAY_STORE_INSTALLER) { obj.put(k, PLAY_STORE_INSTALLER); changed = true }
                        continue
                    }
                    k in DEV_OPTIONS_KEYS && v is Boolean -> {
                        if (v) { obj.put(k, false); changed = true }
                        continue
                    }
                    k in DEVICE_BINDING_KEYS && v is String -> {
                        val id = getOrCreateDeviceBindingId()
                        if (v != id) { obj.put(k, id); changed = true }
                        continue
                    }
                    k in SECURITY_FLAG_KEYS && v is Boolean -> {
                        if (v) { obj.put(k, false); changed = true }
                        continue
                    }
                }
            } else {
                if (k in OUTGOING_BODY_KEYS && v is Boolean) {
                    if (v) { obj.put(k, false); changed = true }
                    continue
                }
            }

            when (v) {
                is JSONObject -> if (rewriteJsonObject(v, bridgeMode)) changed = true
                is JSONArray -> if (rewriteJsonArray(v, bridgeMode)) changed = true
            }
        }
        return changed
    }

    private fun rewriteJsonArray(arr: JSONArray, bridgeMode: Boolean): Boolean {
        var changed = false
        for (i in 0 until arr.length()) {
            when (val v = arr.opt(i)) {
                is JSONObject -> if (rewriteJsonObject(v, bridgeMode)) changed = true
                is JSONArray -> if (rewriteJsonArray(v, bridgeMode)) changed = true
            }
        }
        return changed
    }

    private fun sanitizeOutgoingBody(rawBytes: ByteArray): ByteArray? {
        val text = String(rawBytes, StandardCharsets.UTF_8).trim()
        if (!text.startsWith("{") && !text.startsWith("[")) return null

        return try {
            if (text.startsWith("{")) {
                val obj = JSONObject(text)
                if (rewriteJsonObject(obj, bridgeMode = false)) {
                    obj.toString().toByteArray(StandardCharsets.UTF_8)
                } else {
                    null
                }
            } else {
                val arr = JSONArray(text)
                if (rewriteJsonArray(arr, bridgeMode = false)) {
                    arr.toString().toByteArray(StandardCharsets.UTF_8)
                } else {
                    null
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun hookOkHttp(cl: ClassLoader) {
        val requestBuilderClass = XposedHelpers.findClassIfExists("okhttp3.Request\$Builder", cl) ?: return
        val requestBodyClass = XposedHelpers.findClassIfExists("okhttp3.RequestBody", cl) ?: return
        val okioBufferClass = XposedHelpers.findClassIfExists("okio.Buffer", cl) ?: return

        try {
            XposedBridge.hookAllMethods(
                requestBuilderClass,
                "build",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam<*>) {
                        val request = param.result ?: return
                        val url = XposedHelpers.callMethod(request, "url")?.toString() ?: return
                        if (!url.contains(SECURITY_ACTIVITY_ENDPOINT, ignoreCase = true)) return

                        val body = XposedHelpers.callMethod(request, "body") ?: return
                        val buffer = okioBufferClass.getDeclaredConstructor().newInstance()
                        XposedHelpers.callMethod(body, "writeTo", buffer)
                        val bytes = XposedHelpers.callMethod(buffer, "readByteArray") as? ByteArray ?: return

                        val sanitized = sanitizeOutgoingBody(bytes) ?: return
                        val contentType = XposedHelpers.callMethod(body, "contentType")
                        val newBody = createOkHttpRequestBody(requestBodyClass, contentType, sanitized) ?: return

                        val method = XposedHelpers.callMethod(request, "method") as? String ?: "POST"
                        val newBuilder = XposedHelpers.callMethod(request, "newBuilder")
                        XposedHelpers.callMethod(newBuilder, "method", method, newBody)
                        param.result = XposedHelpers.callMethod(newBuilder, "build")
                        log.d { "Sanitized outgoing OkHttp SecurityActivityService body" }
                    }
                }
            )
            log.d { "Hooked okhttp3.Request\$Builder.build for SecurityActivityService" }
        } catch (t: Throwable) {
            log.w(t) { "Failed to hook OkHttp Request.Builder.build" }
        }
    }

    private fun createOkHttpRequestBody(
        requestBodyClass: Class<*>,
        contentType: Any?,
        bytes: ByteArray
    ): Any? {
        return try {
            XposedHelpers.callStaticMethod(requestBodyClass, "create", contentType, bytes)
        } catch (_: Throwable) {
            try {
                XposedHelpers.callStaticMethod(requestBodyClass, "create", bytes, contentType)
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun hookHttpUrlConnection() {
        if (!httpUrlHooked.compareAndSet(false, true)) return

        try {
            XposedBridge.hookAllMethods(
                HttpURLConnection::class.java,
                "getOutputStream",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam<*>) {
                        val conn = param.thisObject as? HttpURLConnection ?: return
                        val url = conn.url?.toString() ?: return
                        if (!url.contains(SECURITY_ACTIVITY_ENDPOINT, ignoreCase = true)) return

                        val realOut = param.result as? OutputStream ?: return
                        if (wrappedStreams.contains(realOut)) return

                        val wrapped = SanitizingOutputStream(realOut)
                        wrappedStreams.add(wrapped)
                        param.result = wrapped
                    }
                }
            )
            log.d { "Hooked HttpURLConnection.getOutputStream for SecurityActivityService" }
        } catch (t: Throwable) {
            log.w(t) { "Failed to hook HttpURLConnection.getOutputStream" }
        }
    }

    private class SanitizingOutputStream(
        private val target: OutputStream
    ) : FilterOutputStream(target) {

        private val buffer = ByteArrayOutputStream()
        private var flushed = false

        override fun write(b: Int) {
            buffer.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            buffer.write(b, off, len)
        }

        override fun flush() {
            flushSanitized()
            target.flush()
        }

        override fun close() {
            flushSanitized()
            target.close()
        }

        private fun flushSanitized() {
            if (flushed || buffer.size() == 0) return
            flushed = true
            val raw = buffer.toByteArray()
            val sanitized = sanitizeOutgoingBody(raw)
            if (sanitized != null) {
                log.d { "Sanitized outgoing HttpURLConnection SecurityActivityService body" }
                target.write(sanitized)
            } else {
                target.write(raw)
            }
        }
    }
}
