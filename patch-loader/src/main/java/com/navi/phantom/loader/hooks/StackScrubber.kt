package com.navi.phantom.loader.hooks

import co.touchlab.kermit.Logger
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.io.File
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Scrubs loader and Xposed framework artifacts from Java runtime inspection surfaces:
 * - `Throwable.getStackTrace()` (including cause chains)
 * - `Thread.getStackTrace()` and `Thread.getAllStackTraces()`
 * - `System.getProperty("java.class.path")`
 * - `ClassLoader.toString()`
 */
object StackScrubber {

    private val log = Logger.withTag("Phantom-StackScrubber")
    private val applied = AtomicBoolean(false)

    private val FRAME_CLASS_PREFIXES = arrayOf(
        "com.navi.phantom.",
        "org.lsposed.",
        "de.robv.android.xposed.",
        "io.github.libxposed.",
        "LSPHooker_",
        "EdHooker_"
    )

    private val PATH_TOKENS = arrayOf(
        "phantom",
        "lspatch",
        "lsposed",
        "meta-loader",
        "loader.dex"
    )

    @JvmStatic
    fun apply() {
        if (!applied.compareAndSet(false, true)) return

        hookThrowableGetStackTrace()
        hookThreadStackTrace()
        hookSystemGetProperty()
        hookClassLoaderToString()
    }

    private fun isLoaderFrame(element: StackTraceElement): Boolean {
        val cls = element.className ?: return false
        return FRAME_CLASS_PREFIXES.any { cls.startsWith(it) }
    }

    private fun scrubTrace(trace: Array<StackTraceElement>): Array<StackTraceElement> {
        var hasLoader = false
        for (frame in trace) {
            if (isLoaderFrame(frame)) {
                hasLoader = true
                break
            }
        }
        if (!hasLoader) return trace
        return trace.filterNot { isLoaderFrame(it) }.toTypedArray()
    }

    private fun scrubCauseChain(root: Throwable) {
        val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = root.cause
        while (current != null && visited.add(current)) {
            runCatching {
                val trace = current.stackTrace
                val scrubbed = scrubTrace(trace)
                if (scrubbed !== trace) {
                    current.stackTrace = scrubbed
                }
            }
            current = current.cause
        }
    }

    private fun hookThrowableGetStackTrace() {
        try {
            XposedHelpers.findAndHookMethod(
                Throwable::class.java,
                "getStackTrace",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam<*>) {
                        val self = param.thisObject as? Throwable
                        if (self != null) {
                            scrubCauseChain(self)
                        }
                        @Suppress("UNCHECKED_CAST")
                        val trace = param.result as? Array<StackTraceElement> ?: return
                        param.result = scrubTrace(trace)
                    }
                }
            )
            log.d { "Hooked Throwable.getStackTrace()" }
        } catch (t: Throwable) {
            log.w(t) { "Failed to hook Throwable.getStackTrace()" }
        }
    }

    private fun hookThreadStackTrace() {
        try {
            XposedHelpers.findAndHookMethod(
                Thread::class.java,
                "getStackTrace",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam<*>) {
                        @Suppress("UNCHECKED_CAST")
                        val trace = param.result as? Array<StackTraceElement> ?: return
                        param.result = scrubTrace(trace)
                    }
                }
            )
            log.d { "Hooked Thread.getStackTrace()" }
        } catch (t: Throwable) {
            log.w(t) { "Failed to hook Thread.getStackTrace()" }
        }

        try {
            XposedHelpers.findAndHookMethod(
                Thread::class.java,
                "getAllStackTraces",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam<*>) {
                        @Suppress("UNCHECKED_CAST")
                        val map = param.result as? Map<Thread, Array<StackTraceElement>> ?: return
                        val copy = HashMap<Thread, Array<StackTraceElement>>(map.size)
                        for ((thread, trace) in map) {
                            copy[thread] = scrubTrace(trace)
                        }
                        param.result = copy
                    }
                }
            )
            log.d { "Hooked Thread.getAllStackTraces()" }
        } catch (t: Throwable) {
            log.d { "Thread.getAllStackTraces hook skipped: ${t.message}" }
        }
    }

    private fun hookSystemGetProperty() {
        try {
            XposedBridge.hookAllMethods(
                System::class.java,
                "getProperty",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam<*>) {
                        val key = param.args.firstOrNull() as? String ?: return
                        if (key != "java.class.path") return
                        val value = param.result as? String ?: return
                        param.result = sanitizeClassPath(value)
                    }
                }
            )
            log.d { "Hooked System.getProperty(java.class.path)" }
        } catch (t: Throwable) {
            log.w(t) { "Failed to hook System.getProperty" }
        }
    }

    private fun hookClassLoaderToString() {
        try {
            XposedHelpers.findAndHookMethod(
                ClassLoader::class.java,
                "toString",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam<*>) {
                        val str = param.result as? String ?: return
                        if (containsLoaderToken(str)) {
                            param.result = sanitizeClassLoaderString(str)
                        }
                    }
                }
            )
            log.d { "Hooked ClassLoader.toString()" }
        } catch (t: Throwable) {
            log.w(t) { "Failed to hook ClassLoader.toString()" }
        }
    }

    private fun containsLoaderToken(value: String): Boolean {
        val lower = value.lowercase()
        return PATH_TOKENS.any { lower.contains(it) }
    }

    private fun sanitizeClassPath(classPath: String): String {
        if (!containsLoaderToken(classPath)) return classPath
        return classPath
            .split(File.pathSeparator)
            .filterNot { containsLoaderToken(it) }
            .joinToString(File.pathSeparator)
    }

    private fun sanitizeClassLoaderString(raw: String): String {
        // Strip dex/zip/native path entries mentioning loader tokens inside BaseDexClassLoader.toString()
        val cleaned = raw
            .replace(Regex("""(?:zip file|dex file|directory)\s*"[^"]*(?:phantom|lspatch|lsposed|meta-loader|loader\.dex)[^"]*"\s*,?\s*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""[^,\[\]"]*(?:phantom|lspatch|lsposed|meta-loader|loader\.dex)[^,\[\]"]*\s*,?\s*""", RegexOption.IGNORE_CASE), "")
            .replace(",]", "]")
            .replace(", ]", "]")
        return cleaned
    }
}
