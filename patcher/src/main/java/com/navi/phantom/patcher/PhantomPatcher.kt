package com.navi.phantom.patcher

import co.touchlab.kermit.Logger
import com.android.apksig.ApkSigner
import com.android.apksig.ApkVerifier
import com.android.tools.build.apkzlib.zip.AlignmentRules
import com.android.tools.build.apkzlib.zip.ZFile
import com.android.tools.build.apkzlib.zip.ZFileOptions
import com.beust.jcommander.JCommander
import com.beust.jcommander.Parameter
import com.beust.jcommander.ParameterException
import com.navi.phantom.patcher.util.ApkSignatureHelper
import com.navi.phantom.patcher.util.ManifestParser
import com.navi.phantom.shared.ApksBundleHelper
import com.navi.phantom.shared.Constants
import com.navi.phantom.shared.Constants.CONFIG_ASSET_PATH
import com.navi.phantom.shared.Constants.ORIGINAL_APK_ASSET_PATH
import com.navi.phantom.shared.Constants.PROXY_APP_COMPONENT_FACTORY
import com.navi.phantom.shared.LSPConfig
import com.navi.phantom.shared.PatchConfig
import com.wind.meditor.core.ManifestEditor
import com.wind.meditor.property.AttributeItem
import com.wind.meditor.property.ModificationProperty
import com.wind.meditor.utils.NodeValue
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.apache.commons.io.FilenameUtils
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Locale

class PhantomPatcher(args: Array<String>) {

    private val log = Logger.withTag("Phantom")

    /**
     * Callback interface for reporting patching progress.
     */
    fun interface ProgressCallback {
        fun onProgress(step: String, details: String)
    }

    internal data class PatchedOriginInfo(
        val tempFile: File,
        val previousConfig: PatchConfig?
    )

    internal fun extractOriginIfPatched(apkFile: File): PatchedOriginInfo? {
        try {
            java.util.zip.ZipFile(apkFile).use { zip ->
                val originEntry = zip.getEntry(Constants.ORIGINAL_APK_ASSET_PATH)
                    ?: zip.getEntry(Constants.LSP_ORIGINAL_APK_ASSET_PATH)
                    ?: return null

                log.i { "Detected already patched APK: ${apkFile.name}, extracting embedded origin..." }
                val tempFile = File.createTempFile("phantom-origin-", ".apk")
                tempFile.outputStream().use { out ->
                    zip.getInputStream(originEntry).use { input ->
                        input.copyTo(out)
                    }
                }

                val configEntry = zip.getEntry(Constants.CONFIG_ASSET_PATH)
                    ?: zip.getEntry(Constants.LSP_CONFIG_ASSET_PATH)

                val previousConfig = configEntry?.let { entry ->
                    runCatching {
                        zip.getInputStream(entry).use { input ->
                            val jsonStr = input.reader(StandardCharsets.UTF_8).readText()
                            val jsonParser = Json { ignoreUnknownKeys = true; isLenient = true }
                            jsonParser.decodeFromString<PatchConfig>(jsonStr)
                        }
                    }.getOrNull()
                }

                return PatchedOriginInfo(tempFile, previousConfig)
            }
        } catch (e: Exception) {
            log.w(e) { "Failed to extract origin from ${apkFile.name}" }
            throw PatchError("Failed to extract original APK from already-patched file: ${e.message}", e)
        }
    }

    /**
     * Represents a recoverable patching error.
     * Extends Exception (not Error) because these are application-level errors
     * that should be caught and displayed to the user, not JVM errors.
     */
    class PatchError : Exception {
        constructor(message: String, cause: Throwable) : super(message, cause)
        constructor(message: String) : super(message)
    }

    @Parameter(description = "apk(s) or .apks bundle(s)")
    private var apkPaths: MutableList<String> = mutableListOf()

    @Parameter(names = ["-h", "--help"], help = true, order = 0, description = "Print this message")
    private var help = false

    @Parameter(names = ["-o", "--output"], description = "Output directory")
    private var outputPath = "."

    @Parameter(names = ["-f", "--force"], description = "Force overwrite exists output file")
    private var forceOverwrite = false

    @Parameter(names = ["-d", "--debuggable"], description = "Set app to be debuggable")
    private var debuggableFlag = false

    @Parameter(names = ["-l", "--sigbypasslv"], description = "Signature bypass level. 0 (disable), 1 (pm), 2 (pm+openat), 3 (pm+openat+svc). default 0")
    private var sigbypassLevel = 0

    @Parameter(names = ["--injectdex"], description = "Inject directly the loader dex file into the original application package")
    private var injectDex = false

    @Parameter(names = ["-k", "--keystore"], arity = 4, description = "Set custom signature keystore. Followed by 4 arguments: keystore path, keystore password, keystore alias, keystore alias password")
    private var keystoreArgs: MutableList<String?> = mutableListOf(null, "123456", "key0", "123456")

    @Parameter(names = ["-r", "--allowdown"], description = "Allow downgrade installation by overriding versionCode to 1 (In most cases, the app can still get the correct versionCode)")
    private var overrideVersionCode = false

    @Parameter(names = ["--version-code"], description = "Set the patched app's versionCode to this value (e.g. 1, so a later build can be installed over it)")
    private var versionCodeOverride: Int? = null

    @Parameter(names = ["--add-permission"], description = "Add a <uses-permission> to the manifest (repeatable). A bare name is prefixed with android.permission.")
    private var addedPermissions: MutableList<String> = mutableListOf()

    @Parameter(names = ["--manager-package"], description = "The manager package a manager-mode app binds to at runtime")
    private var managerPackageName: String? = null

    @Parameter(names = ["--manager-apk"], description = "Manager APK path to embed in config")
    private var managerApkPath: String? = null

    @Parameter(names = ["-v", "--verbose"], description = "Verbose output")
    private var verbose = false

    private val jCommander: JCommander

    init {
        jCommander = JCommander.newBuilder().addObject(this).build()
        try {
            jCommander.parse(*args)
        } catch (e: ParameterException) {
            log.e { e.message ?: "Parameter error" }
            help = true
        }
        if (apkPaths.isEmpty()) {
            log.e { "No apk or .apks bundle specified" }
            help = true
        }
    }

    @Throws(PatchError::class, IOException::class)
    fun doCommandLine() {
        val outputDir = File(outputPath)
        outputDir.mkdirs()

        val expandedApkPaths = mutableListOf<String>()
        var tempDir: File? = null

        for (path in apkPaths) {
            if (ApksBundleHelper.isBundleAny(path)) {
                log.i { "Extracting bundle: $path" }
                if (tempDir == null) {
                    tempDir = Files.createTempDirectory("phantom-bundle-").toFile()
                    Runtime.getRuntime().addShutdownHook(Thread {
                        tempDir?.walkBottomUp()?.forEach { it.delete() }
                    })
                }
                val extracted = ApksBundleHelper.extractBundle(File(path), tempDir)
                log.i { "Extracted ${extracted.size} APK(s) from bundle" }
                for (apkPath in extracted) {
                    log.d { "  - ${File(apkPath).name}" }
                }
                expandedApkPaths.addAll(extracted)
            } else {
                expandedApkPaths.add(path)
            }
        }

        // Order base APK first while preserving the exact relative order of all splits
        val orderedPaths = expandedApkPaths.withIndex()
            .sortedWith(compareBy<IndexedValue<String>> { isLikelySplitApk(File(it.value)) }.thenBy { it.index })
            .map { it.value }
        apkPaths = orderedPaths.toMutableList()

        val isMultiApk = apkPaths.size > 1
        val patchedFiles = mutableListOf<File>()

        for (apk in apkPaths) {
            val srcApkFile = File(apk).absoluteFile
            val apkFileName = srcApkFile.name
            val splitEntry = isMultiApk && isLikelySplitApk(srcApkFile)

            val outputFile = if (isMultiApk) {
                File(outputDir, apkFileName).absoluteFile
            } else {
                File(
                    outputDir,
                    String.format(
                        Locale.ROOT,
                        "%s-%d%s",
                        FilenameUtils.getBaseName(apkFileName),
                        LSPConfig.instance.VERSION_CODE,
                        Constants.PATCH_FILE_SUFFIX
                    )
                ).absoluteFile
            }

            if (outputFile.exists() && !forceOverwrite) {
                throw PatchError("$outputPath exists. Use --force to overwrite")
            }
            log.i { "Processing $srcApkFile -> $outputFile" }

            patch(srcApkFile, outputFile, isSplit = splitEntry)
            patchedFiles.add(outputFile)
        }

        if (patchedFiles.size > 1) {
            writeInstallerScripts(outputDir, patchedFiles)
            log.i { "Done. install-multiple-ready directory: ${outputDir.absolutePath} (${patchedFiles.size} APKs)" }
        } else if (patchedFiles.size == 1) {
            log.i { "Done. Output APK: ${patchedFiles[0].absolutePath}" }
        }
    }

    private fun isLikelySplitApk(apkFile: File): Boolean {
        val name = apkFile.name
        if (name.startsWith("split_") || name.startsWith("config.")) return true
        return try {
            ZFile.openReadOnly(apkFile).use { zf ->
                val manifestEntry = zf.get(ANDROID_MANIFEST_XML) ?: return false
                manifestEntry.open().use { input ->
                    ManifestParser.parseManifestFile(input).getOrNull()?.isSplit == true
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun writeInstallerScripts(outputDir: File, apks: List<File>) {
        val quotedNames = apks.joinToString(" ") { "\"${it.name}\"" }

        val shFile = File(outputDir, "install.sh")
        shFile.writeText(
            """
            |#!/usr/bin/env sh
            |set -eu
            |DIR="${'$'}(cd "${'$'}(dirname "${'$'}0")" && pwd)"
            |cd "${'$'}DIR"
            |adb install-multiple -r $quotedNames
            |""".trimMargin(),
            StandardCharsets.UTF_8
        )
        shFile.setExecutable(true, false)

        val batFile = File(outputDir, "install.bat")
        batFile.writeText(
            """
            |@echo off
            |setlocal
            |pushd "%~dp0"
            |adb install-multiple -r $quotedNames
            |popd
            |""".trimMargin(),
            StandardCharsets.UTF_8
        )
        log.i { "Generated installer scripts: ${shFile.name}, ${batFile.name}" }
    }

    private var cachedSigningEntry: KeyStore.PrivateKeyEntry? = null

    @Synchronized
    private fun getOrLoadSigningEntry(): KeyStore.PrivateKeyEntry {
        cachedSigningEntry?.let { return it }
        val keyStore = KeyStore.getInstance("BKS")
        if (keystoreArgs[0] == null) {
            log.i { "Loading default keystore..." }
            val keystoreStream = javaClass.classLoader?.getResourceAsStream("assets/keystore")
                ?: throw PatchError("Default keystore resource not found")
            keystoreStream.use { inputStream ->
                keyStore.load(inputStream, keystoreArgs[1]!!.toCharArray())
            }
        } else {
            log.i { "Loading custom keystore..." }
            FileInputStream(keystoreArgs[0]!!).use { inputStream ->
                keyStore.load(inputStream, keystoreArgs[1]!!.toCharArray())
            }
        }
        val entry = keyStore.getEntry(
            keystoreArgs[2],
            KeyStore.PasswordProtection(keystoreArgs[3]!!.toCharArray())
        ) as KeyStore.PrivateKeyEntry
        cachedSigningEntry = entry
        return entry
    }

    @Throws(PatchError::class, IOException::class)
    @JvmOverloads
    fun patch(
        srcApkFile: File,
        outputFile: File,
        isSplit: Boolean = false,
        onProgress: ProgressCallback? = null
    ) {
        if (!srcApkFile.exists()) {
            throw PatchError("The source apk file does not exist. Please provide a correct path.")
        }

        outputFile.delete()

        log.d { "apk path: $srcApkFile" }
        log.i { "Parsing original apk..." }
        onProgress?.onProgress("PARSE_APK", srcApkFile.name)

        val patchedInfo = extractOriginIfPatched(srcApkFile)
        val effectiveSrcFile = patchedInfo?.tempFile ?: srcApkFile
        val previousConfig = patchedInfo?.previousConfig
        val alignedTempFile = File.createTempFile("phantom-aligned-", ".apk", outputFile.parentFile).apply {
            delete()
        }
        var minSdkForSigning = 28

        try {
            val signingEntry = try {
                onProgress?.onProgress("SETUP_SIGNING", "Configuring APK signature")
                getOrLoadSigningEntry()
            } catch (e: Exception) {
                throw PatchError("Failed to load signing key", e)
            }

            ZFile.openReadWrite(alignedTempFile, Z_FILE_OPTIONS).use { dstZFile ->
                var originalSignature: String? = null
                if (sigbypassLevel > 0) {
                    onProgress?.onProgress("EXTRACT_SIGNATURE", "For signature bypass")
                    originalSignature = ApkSignatureHelper.getApkSignInfo(effectiveSrcFile.absolutePath)
                        ?: previousConfig?.originalSignature
                    if (originalSignature.isNullOrEmpty()) {
                        throw PatchError("get original signature failed")
                    }
                    log.d { "Original signature\n$originalSignature" }
                }

                var appComponentFactory: String?
                val minSdkVersion: Int
                val isSplitManifest: Boolean
                ZFile.openReadOnly(effectiveSrcFile).use { peekZFile ->
                    val peekManifest = peekZFile.get(ANDROID_MANIFEST_XML)
                        ?: throw PatchError("Provided file is not a valid apk")
                    peekManifest.open().use { inputStream ->
                        val pair = ManifestParser.parseManifestFile(inputStream)
                            .getOrElse { throw PatchError("Failed to parse AndroidManifest.xml", it) }
                        appComponentFactory = pair.appComponentFactory
                        minSdkVersion = pair.minSdkVersion
                        isSplitManifest = pair.isSplit
                        log.d { "original appComponentFactory class: $appComponentFactory" }
                        log.d { "original minSdkVersion: $minSdkVersion" }
                        log.d { "isSplitManifest: $isSplitManifest" }
                    }
                }
                minSdkForSigning = if (minSdkVersion > 0) minSdkVersion else 21

                if (appComponentFactory == null ||
                    appComponentFactory == PROXY_APP_COMPONENT_FACTORY ||
                    appComponentFactory.endsWith(".LSPAppComponentFactoryStub")
                ) {
                    val fallback = previousConfig?.appComponentFactory
                    if (fallback != null &&
                        fallback != PROXY_APP_COMPONENT_FACTORY &&
                        !fallback.endsWith(".LSPAppComponentFactoryStub")
                    ) {
                        appComponentFactory = fallback
                    } else {
                        appComponentFactory = null
                    }
                }

            val effectiveVersionCode = versionCodeOverride ?: if (overrideVersionCode) 1 else null
            val isSplitApk = isSplit ||
                isSplitManifest ||
                srcApkFile.name.startsWith("split_") ||
                srcApkFile.name.startsWith("config.")
            val skipSplit = isSplitApk && appComponentFactory == null
            if (skipSplit) {
                log.i { "Packing split apk..." }
                ZFile.openReadOnly(effectiveSrcFile).use { srcZFile ->
                    if (effectiveVersionCode != null) {
                        log.d { "Updating split apk versionCode to $effectiveVersionCode" }
                        val manifestEntry = srcZFile.get(ANDROID_MANIFEST_XML)
                            ?: throw PatchError("Provided split file is not a valid apk")
                        val property = ModificationProperty()
                        property.addManifestAttribute(AttributeItem(NodeValue.Manifest.VERSION_CODE, effectiveVersionCode))
                        val os = ByteArrayOutputStream()
                        ManifestEditor(manifestEntry.open(), os, property).processManifest()
                        os.flush()
                        os.close()
                        dstZFile.add(ANDROID_MANIFEST_XML, ByteArrayInputStream(os.toByteArray()))
                    }

                    for (entry in srcZFile.entries()) {
                        val name = entry.centralDirectoryHeader.name
                        if (dstZFile.get(name) != null) continue
                        if (name.startsWith("META-INF") &&
                            (name.endsWith(".SF") || name.endsWith(".MF") || name.endsWith(".RSA") ||
                                name.endsWith(".DSA") || name.endsWith(".EC"))
                        ) {
                            continue
                        }
                        val mayCompress = !name.endsWith(".so", ignoreCase = true) &&
                            !name.endsWith(".arsc", ignoreCase = true)
                        entry.open().use { input ->
                            dstZFile.add(name, input, mayCompress)
                        }
                    }
                    dstZFile.realign()
                }
            } else {
                val srcZFile = dstZFile.addNestedZip({ ORIGINAL_APK_ASSET_PATH }, effectiveSrcFile, false)
                val manifestEntry = srcZFile.get(ANDROID_MANIFEST_XML)
                    ?: throw PatchError("Provided file is not a valid apk")

                log.i { "Patching apk..." }
                onProgress?.onProgress("MODIFY_MANIFEST", "Injecting component factory")

                val normalizedPermissions = addedPermissions.mapNotNull {
                    val n = normalizePermission(it)
                    if (n.isNotEmpty()) n else null
                }.distinct()

                val config = PatchConfig(
                    debuggable = debuggableFlag,
                    overrideVersionCode = overrideVersionCode || versionCodeOverride != null,
                    sigBypassLevel = sigbypassLevel,
                    originalSignature = originalSignature,
                    appComponentFactory = appComponentFactory,
                    managerApkPath = managerApkPath,
                    addedPermissions = if (normalizedPermissions.isNotEmpty()) normalizedPermissions else null,
                    versionCodeOverride = effectiveVersionCode,
                    managerPackageName = managerPackageName
                )
                val configBytes = Json.encodeToString(config).toByteArray(StandardCharsets.UTF_8)
                val metadata = Base64.getEncoder().encodeToString(configBytes)

                try {
                    ByteArrayInputStream(modifyManifestFile(manifestEntry.open(), metadata, minSdkVersion, effectiveVersionCode, normalizedPermissions)).use { inputStream ->
                        dstZFile.add(ANDROID_MANIFEST_XML, inputStream)
                    }
                } catch (e: Throwable) {
                    throw PatchError("Error when modifying manifest", e)
                }

                log.i { "Adding config..." }
                onProgress?.onProgress("ADD_CONFIG", "Embedding bootstrap configuration")
                try {
                    ByteArrayInputStream(configBytes).use { inputStream ->
                        dstZFile.add(CONFIG_ASSET_PATH, inputStream)
                    }
                } catch (e: Throwable) {
                    throw PatchError("Error when saving config", e)
                }

                log.i { "Adding metaloader dex..." }
                onProgress?.onProgress("ADD_METALOADER", "Injecting metaloader.dex")
                try {
                    val metaLoaderStream = javaClass.classLoader?.getResourceAsStream(Constants.META_LOADER_DEX_ASSET_PATH)
                        ?: throw PatchError("Meta loader dex resource not found")
                    metaLoaderStream.use { inputStream ->
                        if (!injectDex) {
                            dstZFile.add("classes.dex", inputStream)
                        } else {
                            val dexCount = srcZFile.entries().count { entry ->
                                val name = entry.centralDirectoryHeader.name
                                name.startsWith("classes") && name.endsWith(".dex")
                            } + 1
                            dstZFile.add("classes$dexCount.dex", inputStream)
                        }
                    }
                } catch (e: Throwable) {
                    throw PatchError("Error when adding dex", e)
                }

                log.d { "Creating nested apk link..." }
                onProgress?.onProgress("CREATE_LINKS", "Linking original APK entries")

                for (entry in srcZFile.entries()) {
                    val name = entry.centralDirectoryHeader.name
                    if (dstZFile.get(name) != null) continue
                    if (!injectDex && name.startsWith("classes") && name.endsWith(".dex")) continue
                    if (name == "AndroidManifest.xml") continue
                    if (name.startsWith("META-INF") &&
                        (name.endsWith(".SF") || name.endsWith(".MF") || name.endsWith(".RSA") ||
                            name.endsWith(".DSA") || name.endsWith(".EC"))
                    ) continue
                    if (name.endsWith(".so", ignoreCase = true)) {
                        entry.open().use { input ->
                            dstZFile.add(name, input, false)
                        }
                    } else {
                        srcZFile.addFileLink(name, name)
                    }
                }

                dstZFile.realign()
            }

            log.i { "Writing aligned apk..." }
            onProgress?.onProgress("WRITE_APK", "Finalizing aligned APK")
            }

            // Sign after zipalign (realign) with v2 + v3 using the single shared key
            val signerConfig = ApkSigner.SignerConfig.Builder(
                "phantom",
                signingEntry.privateKey,
                signingEntry.certificateChain.filterIsInstance<X509Certificate>()
            ).build()

            ApkSigner.Builder(listOf(signerConfig))
                .setInputApk(alignedTempFile)
                .setOutputApk(outputFile)
                .setMinSdkVersion(minSdkForSigning)
                .setV1SigningEnabled(minSdkForSigning < 24)
                .setV2SigningEnabled(true)
                .setV3SigningEnabled(true)
                .build()
                .sign()

            val verifyResult = ApkVerifier.Builder(outputFile)
                .setMinCheckedPlatformVersion(minSdkForSigning)
                .build()
                .verify()
            if (!verifyResult.isVerified || !verifyResult.isVerifiedUsingV2Scheme || !verifyResult.isVerifiedUsingV3Scheme) {
                throw PatchError(
                    "APK signature verification failed for ${outputFile.name}: " +
                        "verified=${verifyResult.isVerified}, v2=${verifyResult.isVerifiedUsingV2Scheme}, " +
                        "v3=${verifyResult.isVerifiedUsingV3Scheme}, errors=${verifyResult.errors}"
                )
            }

            onProgress?.onProgress("COMPLETE", outputFile.name)
            log.i { "Done. Output APK (v2+v3 verified): ${outputFile.absolutePath}" }
        } finally {
            alignedTempFile.delete()
            patchedInfo?.tempFile?.delete()
        }
    }

    @Throws(IOException::class)
    private fun modifyManifestFile(
        inputStream: InputStream,
        metadata: String,
        minSdkVersion: Int,
        targetVersionCode: Int?,
        permissionsToAdd: List<String>
    ): ByteArray {
        val property = ModificationProperty()

        if (targetVersionCode != null) {
            property.addManifestAttribute(AttributeItem(NodeValue.Manifest.VERSION_CODE, targetVersionCode))
        }
        property.addApplicationAttribute(AttributeItem(NodeValue.Application.DEBUGGABLE, debuggableFlag))
        property.addApplicationAttribute(AttributeItem("appComponentFactory", PROXY_APP_COMPONENT_FACTORY))
        property.addMetaData(ModificationProperty.MetaData("phantom", metadata))
        property.addUsesPermission("android.permission.QUERY_ALL_PACKAGES")
        for (perm in permissionsToAdd) {
            log.i { "Add permission: $perm" }
            property.addUsesPermission(perm)
        }

        return inputStream.use { input ->
            ByteArrayOutputStream().use { os ->
                ManifestEditor(input, os, property).processManifest()
                os.toByteArray()
            }
        }
    }

    companion object {
        private const val ANDROID_MANIFEST_XML = "AndroidManifest.xml"

        /**
         * Page-aligned entries.
         *
         * The native library and the nested original both have to be mappable straight out of the apk.
         * Using 16 KiB (16384) boundary ensures compatibility with Android 15+ 16KB page size devices
         * as well as standard 4KB page devices.
         */
        private val Z_FILE_OPTIONS = ZFileOptions().setAlignmentRule(
            AlignmentRules.compose(
                AlignmentRules.constantForSuffix(".so", 16384),
                AlignmentRules.constantForSuffix(ORIGINAL_APK_ASSET_PATH, 16384)
            )
        )

        fun normalizePermission(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            if (trimmed.indexOf('.') >= 0) return trimmed
            return "android.permission." + trimmed.uppercase(Locale.ROOT)
        }

        @JvmStatic
        @Throws(IOException::class)
        fun main(vararg args: String) {
            val log = Logger.withTag("Phantom")
            val patcher = PhantomPatcher(arrayOf(*args))
            if (patcher.help) {
                patcher.jCommander.usage()
                return
            }
            try {
                patcher.doCommandLine()
            } catch (e: PatchError) {
                e.printStackTrace(System.err)
            }
        }
    }
}
