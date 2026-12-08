package com.navi.phantom.loader.hooks

import android.content.Context
import android.content.SharedPreferences
import co.touchlab.kermit.Logger
import com.navi.phantom.loader.FlutterBridgeHook
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import org.json.JSONObject
import org.lsposed.lspd.nativebridge.IntegrityBridge
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Handles Play Integrity token caching and Dart-side `/verify-integrity` request rewriting.
 *
 * Modes:
 * - [Mode.PASSTHROUGH]: Let integrity channel results and outgoing requests pass untouched.
 * - [Mode.CACHE]: Persist integrity tokens from the Flutter channel result, keyed by nonce.
 * - [Mode.INJECT]: Substitute the cached/configured token into outgoing `/verify-integrity`
 *   HTTP bodies via [IntegrityBridge] (libflutter.so `SSL_write`).
 */
object IntegrityHook {

    private val log = Logger.withTag("Phantom-Integrity")

    enum class Mode(val code: Int) {
        PASSTHROUGH(0),
        CACHE(1),
        INJECT(2);

        companion object {
            fun fromName(raw: String?): Mode = when (raw?.lowercase()) {
                "cache" -> CACHE
                "inject" -> INJECT
                else -> PASSTHROUGH
            }
        }
    }

    private const val PREFS_NAME = "phantom_integrity_cache"
    private const val PREF_MODE = "mode"
    private const val PREF_TOKENS_JSON = "tokens_by_nonce"
    private const val PREF_LAST_TOKEN = "last_token"

    private const val METHOD_CHANNEL = "io.flutter.plugin.common.MethodChannel"
    private val CHANNEL_PREFIXES = listOf("play_integrity", "flutter_play_integrity", "integrity")
    private val TOKEN_KEYS = setOf("token", "integrityToken", "integrity_token", "playIntegrityToken")
    private val NONCE_KEYS = setOf("nonce", "requestNonce", "request_nonce")

    private val applied = AtomicBoolean(false)

    @Volatile
    private var prefs: SharedPreferences? = null

    @Volatile
    private var currentMode: Mode = Mode.PASSTHROUGH

    @Volatile
    private var lastCapturedNonce: String? = null

    @JvmStatic
    fun apply(context: Context, classLoader: ClassLoader, configMode: String? = null) {
        val ctx = context.applicationContext ?: context
        val p = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = p

        val mode = if (!configMode.isNullOrEmpty()) {
            Mode.fromName(configMode).also { p.edit().putString(PREF_MODE, it.name.lowercase()).apply() }
        } else {
            Mode.fromName(p.getString(PREF_MODE, null))
        }
        setMode(mode)
        loadCachedTokensToNative(p)

        if (!applied.compareAndSet(false, true)) return

        captureIncomingNonces(classLoader)
        registerFlutterBridge()
    }

    @JvmStatic
    fun setMode(mode: Mode) {
        currentMode = mode
        prefs?.edit()?.putString(PREF_MODE, mode.name.lowercase())?.apply()
        runCatching { IntegrityBridge.setMode(mode.code) }
            .onFailure { log.w(it) { "IntegrityBridge.setMode failed" } }
        log.d { "IntegrityHook mode -> $mode" }
    }

    @JvmStatic
    fun getMode(): Mode = currentMode

    @JvmStatic
    fun cacheToken(nonce: String?, token: String) {
        if (token.isEmpty()) return
        val p = prefs
        if (p != null) {
            val map = runCatching {
                JSONObject(p.getString(PREF_TOKENS_JSON, "{}") ?: "{}")
            }.getOrElse { JSONObject() }

            if (!nonce.isNullOrEmpty()) {
                map.put(nonce, token)
            }
            p.edit()
                .putString(PREF_TOKENS_JSON, map.toString())
                .putString(PREF_LAST_TOKEN, token)
                .apply()
        }
        runCatching { IntegrityBridge.setToken(nonce, token) }
    }

    @JvmStatic
    fun getCachedToken(nonce: String?): String? {
        val p = prefs ?: return null
        if (!nonce.isNullOrEmpty()) {
            val map = runCatching {
                JSONObject(p.getString(PREF_TOKENS_JSON, "{}") ?: "{}")
            }.getOrNull()
            val byNonce = map?.optString(nonce)?.takeIf { it.isNotEmpty() }
            if (byNonce != null) return byNonce
        }
        return p.getString(PREF_LAST_TOKEN, null)?.takeIf { it.isNotEmpty() }
    }

    private fun loadCachedTokensToNative(p: SharedPreferences) {
        val last = p.getString(PREF_LAST_TOKEN, null)
        if (!last.isNullOrEmpty()) {
            runCatching { IntegrityBridge.setToken(null, last) }
        }
        val rawMap = p.getString(PREF_TOKENS_JSON, null) ?: return
        runCatching {
            val json = JSONObject(rawMap)
            val keys = json.keys()
            while (keys.hasNext()) {
                val nonce = keys.next()
                val token = json.optString(nonce)
                if (!token.isNullOrEmpty()) {
                    IntegrityBridge.setToken(nonce, token)
                }
            }
        }
    }

    private fun captureIncomingNonces(cl: ClassLoader) {
        val methodChannelClass = XposedHelpers.findClassIfExists(METHOD_CHANNEL, cl) ?: return
        val channelNames = java.util.WeakHashMap<Any, String>()

        try {
            XposedBridge.hookAllConstructors(methodChannelClass, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam<*>) {
                    val instance = param.thisObject ?: return
                    val name = (param.args.getOrNull(1) as? String) ?: return
                    synchronized(channelNames) { channelNames[instance] = name }
                }
            })

            XposedBridge.hookAllMethods(methodChannelClass, "setMethodCallHandler", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam<*>) {
                    val channel = param.thisObject ?: return
                    val name = synchronized(channelNames) { channelNames[channel] } ?: return
                    if (!isIntegrityChannel(name)) return
                    val handler = param.args.firstOrNull() ?: return
                    hookHandlerOnMethodCall(handler.javaClass)
                }
            })
        } catch (t: Throwable) {
            log.w(t) { "Failed to hook MethodChannel for integrity nonce capture" }
        }
    }

    private val hookedHandlerClasses = java.util.Collections.synchronizedSet(mutableSetOf<Class<*>>())

    private fun hookHandlerOnMethodCall(handlerClass: Class<*>) {
        if (!hookedHandlerClasses.add(handlerClass)) return
        runCatching {
            XposedBridge.hookAllMethods(handlerClass, "onMethodCall", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam<*>) {
                    val call = param.args.firstOrNull() ?: return
                    val args = runCatching { XposedHelpers.getObjectField(call, "arguments") }.getOrNull()
                    extractNonce(args)?.let { nonce ->
                        lastCapturedNonce = nonce
                    }
                }
            })
        }
    }

    private fun isIntegrityChannel(channelName: String): Boolean =
        CHANNEL_PREFIXES.any { channelName.startsWith(it, ignoreCase = true) }

    private fun registerFlutterBridge() {
        val rewriter = FlutterBridgeHook.ChannelResultRewriter { channelName, methodName, result ->
            handleChannelResult(channelName, methodName, result)
        }
        for (prefix in CHANNEL_PREFIXES) {
            FlutterBridgeHook.registerPrefixRewriter(prefix, rewriter)
        }
        log.d { "Registered FlutterBridgeHook prefix rewriters for integrity channels" }
    }

    private fun handleChannelResult(channelName: String, methodName: String?, result: Any?): Any? {
        if (result == null) return null

        return when (currentMode) {
            Mode.PASSTHROUGH -> result
            Mode.CACHE -> {
                val nonce = extractNonce(result) ?: lastCapturedNonce
                val token = extractToken(result)
                if (!token.isNullOrEmpty()) {
                    cacheToken(nonce, token)
                    log.d { "Cached integrity token for $channelName#$methodName (nonce=${nonce != null})" }
                }
                result
            }
            Mode.INJECT -> {
                val nonce = extractNonce(result) ?: lastCapturedNonce
                val cached = getCachedToken(nonce) ?: return result
                replaceTokenInResult(result, cached)
            }
        }
    }

    private fun extractNonce(value: Any?): String? = when (value) {
        is Map<*, *> -> NONCE_KEYS.firstNotNullOfOrNull { k -> value[k] as? String }
        is String -> runCatching {
            val obj = JSONObject(value)
            NONCE_KEYS.firstNotNullOfOrNull { k -> obj.optString(k).takeIf { it.isNotEmpty() } }
        }.getOrNull()
        else -> null
    }

    private fun extractToken(value: Any?): String? = when (value) {
        is String -> value.takeIf { !it.trimStart().startsWith("{") }
            ?: runCatching {
                val obj = JSONObject(value)
                TOKEN_KEYS.firstNotNullOfOrNull { k -> obj.optString(k).takeIf { it.isNotEmpty() } }
            }.getOrNull()
        is Map<*, *> -> TOKEN_KEYS.firstNotNullOfOrNull { k -> value[k] as? String }
        else -> null
    }

    private fun replaceTokenInResult(result: Any, token: String): Any {
        return when (result) {
            is String -> {
                if (result.trimStart().startsWith("{")) {
                    runCatching {
                        val obj = JSONObject(result)
                        for (k in TOKEN_KEYS) {
                            if (obj.has(k)) {
                                obj.put(k, token)
                                return@runCatching obj.toString()
                            }
                        }
                        result
                    }.getOrElse { result }
                } else {
                    token
                }
            }
            is Map<*, *> -> {
                val copy = HashMap<Any?, Any?>(result)
                for (k in TOKEN_KEYS) {
                    if (copy.containsKey(k)) {
                        copy[k] = token
                    }
                }
                copy
            }
            else -> result
        }
    }
}
