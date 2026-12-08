package com.navi.phantom.loader.hooks

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Build
import co.touchlab.kermit.Logger
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hides the Phantom and LSPatch manager packages from installed package/app queries
 * and spoofs `Build.TAGS` from `test-keys` to `release-keys`.
 */
object PackageFilter {

    private val log = Logger.withTag("Phantom-PackageFilter")
    private val applied = AtomicBoolean(false)

    private val HIDDEN_PACKAGES = mutableSetOf(
        "com.navi.phantom",
        "com.navi.phantom.ltu",
        "org.lsposed.lspatch",
        "org.lsposed.manager"
    )

    private val HIDDEN_PREFIXES = arrayOf(
        "com.navi.phantom.",
        "org.lsposed.lspatch."
    )

    @JvmStatic
    fun apply(managerPackageName: String? = null) {
        if (!managerPackageName.isNullOrEmpty()) {
            HIDDEN_PACKAGES.add(managerPackageName)
        }
        if (!applied.compareAndSet(false, true)) return

        spoofBuildTags()
        hookInstalledPackages()
        hookInstalledApplications()
    }

    private fun isHiddenPackage(packageName: String?): Boolean {
        if (packageName.isNullOrEmpty()) return false
        if (packageName in HIDDEN_PACKAGES) return true
        return HIDDEN_PREFIXES.any { packageName.startsWith(it) }
    }

    private fun spoofBuildTags() {
        try {
            val current = Build.TAGS
            if (current == null || current.contains("test-keys", ignoreCase = true)) {
                XposedHelpers.setStaticObjectField(Build::class.java, "TAGS", "release-keys")
                log.d { "Spoofed Build.TAGS: '$current' -> 'release-keys'" }
            }
        } catch (t: Throwable) {
            log.w(t) { "Failed to spoof Build.TAGS" }
        }
    }

    private fun hookInstalledPackages() {
        try {
            val apm = Class.forName("android.app.ApplicationPackageManager")
            XposedBridge.hookAllMethods(
                apm,
                "getInstalledPackages",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam<*>) {
                        @Suppress("UNCHECKED_CAST")
                        val list = param.result as? List<PackageInfo> ?: return
                        val filtered = list.filterNot { isHiddenPackage(it.packageName) }
                        if (filtered.size != list.size) {
                            param.result = filtered
                        }
                    }
                }
            )
            log.d { "Hooked getInstalledPackages" }
        } catch (t: Throwable) {
            log.w(t) { "Failed to hook getInstalledPackages" }
        }
    }

    private fun hookInstalledApplications() {
        try {
            val apm = Class.forName("android.app.ApplicationPackageManager")
            XposedBridge.hookAllMethods(
                apm,
                "getInstalledApplications",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam<*>) {
                        @Suppress("UNCHECKED_CAST")
                        val list = param.result as? List<ApplicationInfo> ?: return
                        val filtered = list.filterNot { isHiddenPackage(it.packageName) }
                        if (filtered.size != list.size) {
                            param.result = filtered
                        }
                    }
                }
            )
            log.d { "Hooked getInstalledApplications" }
        } catch (t: Throwable) {
            log.w(t) { "Failed to hook getInstalledApplications" }
        }
    }
}
