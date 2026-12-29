package com.hotupdater

import android.content.Context
import android.os.Build
import android.util.TypedValue
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

interface BuiltInAssetResolver {
    /** Read bytes retained by the native target for the initial app. */
    fun readAsset(assetPath: String): ByteArray? = null

    fun copyIfMatches(
        assetPath: String,
        expectedHash: String,
        destination: File,
    ): Boolean

    /**
     * Copies the packaged asset at [assetPath] when the native build recorded
     * [expectedHash] as the hash of its source, although its packaged bytes
     * differ, as AAPT2's PNG crunch leaves them. Returns the SHA-256 of the
     * copied bytes, or null when the asset is not the same.
     */
    fun copyIfSourceMatches(
        assetPath: String,
        expectedHash: String,
        destination: File,
    ): String? = null

    /**
     * The SHA-256 of the packaged asset at [assetPath] when the native build
     * recorded [expectedHash] as its source; null otherwise. Read from the
     * APK itself, so nothing in app storage can vouch for a file.
     */
    fun packagedHashIfSourceMatches(
        assetPath: String,
        expectedHash: String,
    ): String? = null

    /**
     * Shares opened APKs and one index write between the copies made until
     * the result is closed, which may come from several threads.
     */
    fun openBatch(): AutoCloseable = AutoCloseable {}
}

internal class AndroidBuiltInAssetResolver(
    private val context: Context,
    private val cacheFile: File,
    private val embeddedBundleAsset: String,
    private val artifactEntryPath: String,
    private val alternateResourceType: (String, String) -> String?,
) : BuiltInAssetResolver {
    private data class CachedIndex(
        val packageIdentity: String,
        val locators: MutableMap<String, String>,
    )

    // Covers the index and the batch, not the copies, which run side by side.
    private val lock = Any()
    private var batches = 0
    private var hasUnwrittenIndex = false
    private val sharedApks = mutableMapOf<String, ZipFile>()

    // Both are fixed for this process, which an update of the package ends,
    // so one OTA's copies share one lookup and one read of the index.
    private var cachedPackageIdentity: String? = null
    private var cachedIndex: CachedIndex? = null

    /** Source hashes the native build recorded, by asset path. */
    private val sourceHashes: Map<String, String> by lazy { readSourceHashes() }

    /** Packaged bytes' hashes by locator, read from the APK in this process only. */
    private val packagedHashes = ConcurrentHashMap<String, String>()

    override fun copyIfMatches(
        assetPath: String,
        expectedHash: String,
        destination: File,
    ): Boolean {
        val normalizedPath = RelativePathResolver.normalizeRelativePath(assetPath) ?: return false
        val cachedLocator =
            synchronized(lock) {
                val packageIdentity = packageIdentity() ?: return false
                readIndex(packageIdentity).locators[normalizedPath]
            }
        if (cachedLocator != null && copyLocatorIfMatches(cachedLocator, expectedHash, destination)) return true

        val locator = resolveLocator(normalizedPath) ?: return false
        if (locator == cachedLocator || !copyLocatorIfMatches(locator, expectedHash, destination)) return false
        remember(normalizedPath, locator)
        return true
    }

    override fun copyIfSourceMatches(
        assetPath: String,
        expectedHash: String,
        destination: File,
    ): String? {
        val normalizedPath = RelativePathResolver.normalizeRelativePath(assetPath) ?: return null
        if (!sourceHashes[normalizedPath].equals(expectedHash, ignoreCase = true)) return null
        // Resolved again, never from the cached index in app storage.
        val locator = resolveLocator(normalizedPath) ?: return null
        val packagedHash = copyLocator(locator, destination) { true } ?: return null
        packagedHashes[locator] = packagedHash
        remember(normalizedPath, locator)
        return packagedHash
    }

    override fun packagedHashIfSourceMatches(
        assetPath: String,
        expectedHash: String,
    ): String? {
        val normalizedPath = RelativePathResolver.normalizeRelativePath(assetPath) ?: return null
        if (!sourceHashes[normalizedPath].equals(expectedHash, ignoreCase = true)) return null
        val locator = resolveLocator(normalizedPath) ?: return null
        return packagedHashes[locator] ?: hashLocator(locator)?.also { packagedHashes[locator] = it }
    }

    override fun openBatch(): AutoCloseable {
        synchronized(lock) { batches += 1 }
        return AutoCloseable {
            synchronized(lock) {
                batches -= 1
                if (batches > 0) return@synchronized
                sharedApks.values.forEach { runCatching { it.close() } }
                sharedApks.clear()
                val index = cachedIndex
                if (hasUnwrittenIndex && index != null) writeIndex(index)
                hasUnwrittenIndex = false
            }
        }
    }

    /** Records where [assetPath] was found, for the next install's first try. */
    private fun remember(
        assetPath: String,
        locator: String,
    ) {
        synchronized(lock) {
            val index = readIndex(packageIdentity() ?: return)
            index.locators[assetPath] = locator
            if (batches > 0) hasUnwrittenIndex = true else writeIndex(index)
        }
    }

    /**
     * An opened [apk] and whether the caller closes it. Opening one reads the
     * whole table of its entries, so a batch opens each APK once.
     */
    private fun openApk(apk: File): Pair<ZipFile, Boolean> =
        synchronized(lock) {
            if (batches == 0) {
                ZipFile(apk) to true
            } else {
                sharedApks.getOrPut(apk.absolutePath) { ZipFile(apk) } to false
            }
        }

    private fun hashLocator(locator: String): String? =
        try {
            openLocator(locator)?.use(HashUtils::calculateSHA256)
        } catch (_: Exception) {
            null
        }

    private fun readSourceHashes(): Map<String, String> =
        try {
            val json =
                JSONObject(
                    context.assets
                        .open(SOURCE_HASHES_ASSET)
                        .bufferedReader()
                        .use { it.readText() },
                )
            if (json.optInt("schemaVersion") != SOURCE_HASHES_SCHEMA_VERSION) {
                emptyMap()
            } else {
                val assets = json.optJSONObject("assets") ?: JSONObject()
                assets.keys().asSequence().associateWith { assets.getString(it) }
            }
        } catch (_: Exception) {
            // A build without the record reuses only byte-identical assets.
            emptyMap()
        }

    override fun readAsset(assetPath: String): ByteArray? = resolveLocator(assetPath)?.let(::openLocator)?.use { it.readBytes() }

    private fun resolveLocator(assetPath: String): String? {
        if (assetPath == artifactEntryPath) {
            return try {
                context.assets.open(embeddedBundleAsset).close()
                "asset:$embeddedBundleAsset"
            } catch (_: Exception) {
                null
            }
        }
        if (assetPath.startsWith("assets/") && RelativePathResolver.normalizeRelativePath(assetPath) == assetPath) {
            try {
                context.assets.open(assetPath).use { return "asset:$assetPath" }
            } catch (_: java.io.FileNotFoundException) {
                return null
            }
        }

        val firstSlash = assetPath.indexOf('/')
        if (firstSlash <= 0 || firstSlash == assetPath.lastIndex) return null
        val directory = assetPath.substring(0, firstSlash)
        val filename = assetPath.substring(firstSlash + 1)
        val resourceType = directory.substringBefore('-')
        if (resourceType != "drawable" && resourceType != "raw" && resourceType != "font") return null
        val resourceName = filename.substringBeforeLast('.')
        if (resourceName.isEmpty() || resourceName.any { !(it == '_' || it.isLowerCase() || it.isDigit()) }) {
            return null
        }

        return try {
            var resourceId = context.resources.getIdentifier(resourceName, resourceType, context.packageName)
            if (resourceId == 0) {
                val alternateType = alternateResourceType(resourceType, filename) ?: return null
                resourceId = context.resources.getIdentifier(resourceName, alternateType, context.packageName)
            }
            if (resourceId == 0) return null
            val value = TypedValue()
            val density = densityFor(directory)
            if (density == null) {
                context.resources.getValue(resourceId, value, true)
            } else {
                context.resources.getValueForDensity(resourceId, density, value, true)
                val actualDensity = if (value.density == TypedValue.DENSITY_DEFAULT) 160 else value.density
                if (actualDensity != density) return null
            }
            val entry = value.string?.toString() ?: return null
            installedApks().firstNotNullOfOrNull { apk ->
                try {
                    val (zip, isOwned) = openApk(apk)
                    try {
                        if (zip.getEntry(entry) == null) null else "zip:${apk.absolutePath}!$entry"
                    } finally {
                        if (isOwned) zip.close()
                    }
                } catch (_: Exception) {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun densityFor(directory: String): Int? =
        when (directory.substringAfter('-', "")) {
            "ldpi" -> 120
            "mdpi" -> 160
            "tvdpi" -> 213
            "hdpi" -> 240
            "xhdpi" -> 320
            "xxhdpi" -> 480
            "xxxhdpi" -> 640
            "nodpi", "anydpi" -> TypedValue.DENSITY_NONE
            else -> null
        }

    private fun copyLocatorIfMatches(
        locator: String,
        expectedHash: String,
        destination: File,
    ): Boolean = copyLocator(locator, destination) { it.equals(expectedHash, ignoreCase = true) } != null

    /** Copies the located bytes when [accepts] their SHA-256, and returns it. */
    private fun copyLocator(
        locator: String,
        destination: File,
        accepts: (String) -> Boolean,
    ): String? {
        val input = openLocator(locator) ?: return null
        val tempFile = File(destination.parentFile, "${destination.name}.builtin.tmp")
        return try {
            destination.parentFile?.mkdirs()
            val actualHash = input.use { source -> HashUtils.copyAndHash(source, tempFile) }
            if (!accepts(actualHash)) {
                tempFile.delete()
                null
            } else {
                if (destination.exists()) destination.delete()
                if (!tempFile.renameTo(destination)) {
                    tempFile.copyTo(destination, overwrite = true)
                    tempFile.delete()
                }
                actualHash
            }
        } catch (_: Exception) {
            tempFile.delete()
            null
        }
    }

    private fun openLocator(locator: String): InputStream? {
        return try {
            when {
                locator.startsWith("asset:") -> {
                    context.assets.open(locator.removePrefix("asset:"))
                }

                locator.startsWith("zip:") -> {
                    val separator = locator.indexOf('!', startIndex = 4)
                    if (separator < 0) return null
                    val apk = File(locator.substring(4, separator))
                    if (installedApks().none { it.absolutePath == apk.absolutePath }) return null
                    val (zip, isOwned) = openApk(apk)
                    val entry =
                        zip.getEntry(locator.substring(separator + 1)) ?: run {
                            if (isOwned) zip.close()
                            return null
                        }
                    val stream = zip.getInputStream(entry)
                    object : InputStream() {
                        override fun read(): Int = stream.read()

                        override fun read(
                            buffer: ByteArray,
                            offset: Int,
                            length: Int,
                        ): Int = stream.read(buffer, offset, length)

                        override fun close() {
                            stream.close()
                            if (isOwned) zip.close()
                        }
                    }
                }

                else -> {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun installedApks(): List<File> {
        val info = context.applicationInfo
        return (listOf(info.sourceDir) + info.splitSourceDirs.orEmpty())
            .filterNotNull()
            .map(::File)
            .filter(File::isFile)
    }

    private fun packageIdentity(): String? = cachedPackageIdentity ?: readPackageIdentity()?.also { cachedPackageIdentity = it }

    private fun readPackageIdentity(): String? =
        try {
            val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            val versionCode =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    packageInfo.longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    packageInfo.versionCode.toLong()
                }
            buildString {
                append(context.packageName)
                append('|')
                append(versionCode)
                append('|')
                append(packageInfo.lastUpdateTime)
                installedApks().sortedBy(File::getAbsolutePath).forEach { apk ->
                    append('|')
                    append(apk.absolutePath)
                    append(':')
                    append(apk.length())
                    append(':')
                    append(apk.lastModified())
                }
            }
        } catch (_: Exception) {
            null
        }

    private fun readIndex(packageIdentity: String): CachedIndex {
        cachedIndex?.takeIf { it.packageIdentity == packageIdentity }?.let { return it }
        return readIndexFile(packageIdentity).also { cachedIndex = it }
    }

    private fun readIndexFile(packageIdentity: String): CachedIndex {
        try {
            if (cacheFile.isFile) {
                val json = JSONObject(cacheFile.readText())
                if (json.optInt("schemaVersion") == SCHEMA_VERSION &&
                    json.optString("packageIdentity") == packageIdentity
                ) {
                    val locatorsJson = json.optJSONObject("locators") ?: JSONObject()
                    val locators = mutableMapOf<String, String>()
                    locatorsJson.keys().forEach { path -> locators[path] = locatorsJson.getString(path) }
                    return CachedIndex(packageIdentity, locators)
                }
            }
        } catch (_: Exception) {
            // A corrupt cache is only a missed optimization.
        }
        return CachedIndex(packageIdentity, mutableMapOf())
    }

    private fun writeIndex(index: CachedIndex) {
        try {
            cacheFile.parentFile?.mkdirs()
            val locatorsJson = JSONObject()
            index.locators.toSortedMap().forEach { (path, locator) ->
                locatorsJson.put(path, locator)
            }
            val json =
                JSONObject()
                    .put("schemaVersion", SCHEMA_VERSION)
                    .put("packageIdentity", index.packageIdentity)
                    .put("locators", locatorsJson)
            val tempFile = File(cacheFile.parentFile, "${cacheFile.name}.tmp")
            tempFile.writeText("$json\n")
            if (cacheFile.exists()) cacheFile.delete()
            if (!tempFile.renameTo(cacheFile)) tempFile.delete()
        } catch (_: Exception) {
            // Cache persistence must never block a valid install.
        }
    }

    companion object {
        private const val SCHEMA_VERSION = 1

        /** Written by the native build: see android/hot-updater-builtin-assets.gradle. */
        private const val SOURCE_HASHES_ASSET = "hot-updater-builtin-assets.json"
        private const val SOURCE_HASHES_SCHEMA_VERSION = 1
    }
}
