package app.gaku.updater

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import app.gaku.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Update manager for Gaku-redone.
 * Handles GitHub Release checking, bsdiff delta patch fetching, fallback full APK downloading,
 * SHA-256 verification, FileProvider installation, and Obtainium deep linking.
 */
class UpdateManager(
    private val context: Context,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build(),
) {

    companion object {
        const val GITHUB_OWNER = "ExecuteOrd66"
        const val GITHUB_REPO = "Gaku-redone"
        const val RELEASES_LIST_API_URL = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases?per_page=10"
        const val RELEASES_API_URL = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"
        const val RAW_MANIFEST_URL = "https://raw.githubusercontent.com/$GITHUB_OWNER/$GITHUB_REPO/main/dist/update-manifest.json"
        const val OBTAINIUM_DEEP_LINK = "obtainium://app/https://github.com/$GITHUB_OWNER/$GITHUB_REPO"
        const val OBTAINIUM_INFO_URL = "https://obtainium.imranr.dev/"
        const val GITHUB_RELEASES_WEB_URL = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases"

        /**
         * Splits top-level JSON objects from a JSON string or array using a bracket-depth
         * counting scanner that safely balances braces outside string literals.
         */
        fun splitTopLevelJsonObjects(jsonStr: String): List<String> {
            val result = mutableListOf<String>()
            var depth = 0
            var inString = false
            var escape = false
            var startIndex = -1

            for (i in jsonStr.indices) {
                val c = jsonStr[i]
                if (escape) {
                    escape = false
                    continue
                }
                if (c == '\\' && inString) {
                    escape = true
                    continue
                }
                if (c == '"') {
                    inString = !inString
                    continue
                }
                if (!inString) {
                    if (c == '{') {
                        if (depth == 0) {
                            startIndex = i
                        }
                        depth++
                    } else if (c == '}') {
                        if (depth > 0) {
                            depth--
                            if (depth == 0 && startIndex != -1) {
                                result.add(jsonStr.substring(startIndex, i + 1))
                                startIndex = -1
                            }
                        }
                    }
                }
            }
            return result
        }
    }

    /**
     * Checks if pre-release and nightly updates should be included.
     * Defaults to true if the app is currently running an alpha/beta/rc/nightly build,
     * or if the user explicitly enabled it in Settings.
     */
    fun isPrereleaseChannelEnabled(): Boolean {
        return try {
            val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
            val isCurrentPrerelease = BuildConfig.VERSION_NAME.contains(Regex("alpha|beta|rc|nightly|dev", RegexOption.IGNORE_CASE))
            prefs.getBoolean("include_prereleases", isCurrentPrerelease)
        } catch (e: Exception) {
            true
        }
    }

    /**
     * Returns the currently installed base APK file.
     */
    fun getInstalledBaseApkFile(): File {
        return File(context.applicationInfo.sourceDir)
    }

    /**
     * Computes the SHA-256 checksum of the installed APK.
     */
    fun getInstalledApkSha256(): String {
        return computeSha256(getInstalledBaseApkFile())
    }

    /**
     * Checks for updates by querying GitHub Releases or the fallback static manifest.
     * @param includePrereleases whether to include pre-releases, betas, alphas, and nightlies.
     */
    suspend fun checkForUpdates(includePrereleases: Boolean = isPrereleaseChannelEnabled()): UpdateCheckResult = withContext(Dispatchers.IO) {
        val currentVersionName = BuildConfig.VERSION_NAME
        val currentVersionCode = BuildConfig.VERSION_CODE
        val flavor = BuildConfig.FLAVOR
        val primaryAbi = getDevicePrimaryAbi()
        val baseSha256 = getInstalledApkSha256()

        // 1. Try GitHub Releases API
        val releases = fetchGitHubReleases(includePrereleases)
        val release = releases.firstOrNull()
            ?: fetchFallbackManifestRelease()
            ?: throw IllegalStateException("Could not fetch release information from GitHub API or raw fallback.")

        val isNewer = isVersionNewer(release.versionName, currentVersionName, release.versionCode, currentVersionCode)
        if (!isNewer) {
            return@withContext UpdateCheckResult(
                isUpdateAvailable = false,
                currentVersionName = currentVersionName,
                currentVersionCode = currentVersionCode,
                latestVersionName = release.versionName,
                latestVersionCode = release.versionCode,
                releaseTitle = release.title,
                releaseNotes = release.body,
                releaseUrl = release.htmlUrl,
                targetApkAsset = null,
                deltaPatchAsset = null,
                canUseDelta = false,
                baseApkSha256 = baseSha256,
                patchChain = emptyList(),
            )
        }

        // 2. Look for update-manifest.json or SHA256SUMS.txt in assets across releases
        val manifest = fetchManifestFromAssets(release.assets)
        val sha256Map = fetchSha256SumsFromAssets(release.assets).toMutableMap()
        for (r in releases) {
            if (r != release) {
                val sums = fetchSha256SumsFromAssets(r.assets)
                for ((k, v) in sums) {
                    sha256Map.putIfAbsent(k, v)
                }
            }
        }

        // 3. Find matching APK for flavor and ABI
        var targetApkAsset: ReleaseAsset? = null
        var targetApkSha256: String? = null
        var deltaPatchAsset: ReleaseAsset? = null
        var patchSha256: String? = null
        var fallbackReason: String? = null
        var patchChain: List<PatchStep> = emptyList()
        var baseHashMismatch = false

        if (manifest != null) {
            val flavorPackages = manifest.packages.filter { it.flavor.equals(flavor, ignoreCase = true) }
            val exactHashMatchPkg = if (baseSha256.isNotBlank()) {
                flavorPackages.find { candidate ->
                    candidate.patches.any {
                        it.fromSha256.isNotBlank() && it.fromSha256.equals(baseSha256, ignoreCase = true)
                    }
                }
            } else null

            val pkg = exactHashMatchPkg
                ?: flavorPackages.find { it.abi.equals(primaryAbi, ignoreCase = true) }
                ?: flavorPackages.find { it.abi.equals("universal", ignoreCase = true) }

            if (pkg != null) {
                targetApkAsset = ReleaseAsset(
                    name = pkg.apkName,
                    downloadUrl = pkg.apkUrl,
                    sizeBytes = pkg.apkSizeBytes,
                    contentType = "application/vnd.android.package-archive",
                )
                targetApkSha256 = pkg.apkSha256

                // Check for direct delta patch:
                // 1) Prefer exact non-blank base APK SHA-256 match
                val exactHashPatch = if (baseSha256.isNotBlank()) {
                    pkg.patches.find {
                        it.fromSha256.isNotBlank() && it.fromSha256.equals(baseSha256, ignoreCase = true)
                    }
                } else null

                // 2) Otherwise inspect patches matching currentVersionName
                val versionPatches = if (exactHashPatch == null) {
                    pkg.patches.filter {
                        it.fromVersion.equals(currentVersionName, ignoreCase = true) ||
                            normalizeVersion(it.fromVersion).equals(normalizeVersion(currentVersionName), ignoreCase = true)
                    }
                } else emptyList()

                // Only accept a version-only match when manifest declares no fromSha256
                val selectedPatch = exactHashPatch ?: versionPatches.find { it.fromSha256.isBlank() }

                if (selectedPatch != null) {
                    deltaPatchAsset = ReleaseAsset(
                        name = selectedPatch.patchName,
                        downloadUrl = selectedPatch.patchUrl,
                        sizeBytes = selectedPatch.patchSizeBytes,
                        contentType = "application/octet-stream",
                    )
                    patchSha256 = selectedPatch.patchSha256
                    patchChain = listOf(
                        PatchStep(
                            fromVersion = selectedPatch.fromVersion,
                            toVersion = manifest.versionName,
                            patchAsset = deltaPatchAsset,
                            patchSha256 = selectedPatch.patchSha256,
                            expectedTargetSha256 = pkg.apkSha256,
                        )
                    )
                } else {
                    val mismatchedPatch = versionPatches.firstOrNull {
                        it.fromSha256.isNotBlank() && !it.fromSha256.equals(baseSha256, ignoreCase = true)
                    }
                    if (mismatchedPatch != null) {
                        baseHashMismatch = true
                        fallbackReason = "Installed APK checksum (${baseSha256.take(8)}) differs from release base (${mismatchedPatch.fromSha256.take(8)}); full APK download required."
                    }
                }
            }
        }

        // Fallback asset scanning if manifest did not match
        if (targetApkAsset == null) {
            targetApkAsset = findMatchingApkAsset(release.assets, flavor, primaryAbi)
            if (targetApkAsset != null) {
                targetApkSha256 = sha256Map[targetApkAsset.name]
            }
        }

        if (deltaPatchAsset == null && !baseHashMismatch) {
            val directPatch = findMatchingPatchAsset(release.assets, flavor, primaryAbi, currentVersionName)
            if (directPatch != null) {
                deltaPatchAsset = directPatch
                patchSha256 = sha256Map[directPatch.name]
                patchChain = listOf(
                    PatchStep(
                        fromVersion = currentVersionName,
                        toVersion = release.versionName,
                        patchAsset = directPatch,
                        patchSha256 = patchSha256 ?: "",
                        expectedTargetSha256 = targetApkSha256 ?: "",
                    )
                )
            }
        }

        // 4. Resolve multi-hop patch chain if direct single-hop patch was not found
        if (patchChain.isEmpty() && !baseHashMismatch) {
            val manifestsList = listOfNotNull(manifest)
            val resolvedChain = resolveMultiHopPatchChain(
                startVersion = currentVersionName,
                targetVersion = release.versionName,
                releases = releases,
                manifests = manifestsList,
                flavor = flavor,
                abi = primaryAbi,
                sha256Map = sha256Map,
                baseSha256 = baseSha256,
            )
            if (!resolvedChain.isNullOrEmpty()) {
                patchChain = resolvedChain
                val totalPatchSize = patchChain.sumOf { it.patchAsset.sizeBytes }
                deltaPatchAsset = if (patchChain.size == 1) {
                    patchChain[0].patchAsset
                } else {
                    ReleaseAsset(
                        name = "patch-chain-${patchChain.first().fromVersion}-to-${patchChain.last().toVersion}.patch",
                        downloadUrl = patchChain.first().patchAsset.downloadUrl,
                        sizeBytes = totalPatchSize,
                        contentType = "application/octet-stream",
                    )
                }
                patchSha256 = patchChain.last().patchSha256
                fallbackReason = null
            } else if (fallbackReason == null) {
                fallbackReason = "No delta patch or multi-hop chain found for version $currentVersionName ($primaryAbi)"
            }
        }

        val canUseDelta = patchChain.isNotEmpty() && deltaPatchAsset != null

        UpdateCheckResult(
            isUpdateAvailable = true,
            currentVersionName = currentVersionName,
            currentVersionCode = currentVersionCode,
            latestVersionName = release.versionName,
            latestVersionCode = release.versionCode,
            releaseTitle = release.title,
            releaseNotes = release.body,
            releaseUrl = release.htmlUrl,
            targetApkAsset = targetApkAsset,
            deltaPatchAsset = deltaPatchAsset,
            canUseDelta = canUseDelta,
            baseApkSha256 = baseSha256,
            targetApkSha256 = targetApkSha256,
            patchSha256 = patchSha256,
            fallbackReason = fallbackReason,
            patchChain = patchChain,
        )
    }

    /**
     * Downloads an asset to a local file in the app's cache directory.
     */
    suspend fun downloadAsset(
        asset: ReleaseAsset,
        destinationFile: File,
        expectedSha256: String? = null,
        onProgress: ((bytesDownloaded: Long, totalBytes: Long) -> Unit)? = null,
    ): File = withContext(Dispatchers.IO) {
        destinationFile.parentFile?.mkdirs()
        val tempFile = File(destinationFile.parentFile, destinationFile.name + ".download")

        val request = Request.Builder()
            .url(asset.downloadUrl)
            .header("Accept", "application/octet-stream")
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("Failed to download ${asset.name}: HTTP ${response.code}")
            }
            val body = response.body ?: throw IllegalStateException("Empty response body for ${asset.name}")
            val contentLength = if (body.contentLength() > 0) body.contentLength() else asset.sizeBytes

            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            var bytesDownloaded = 0L

            body.byteStream().use { input ->
                FileOutputStream(tempFile).use { output ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        bytesDownloaded += read
                        onProgress?.invoke(bytesDownloaded, contentLength)
                    }
                }
            }

            val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
            if (expectedSha256 != null && !expectedSha256.equals(actualSha256, ignoreCase = true)) {
                tempFile.delete()
                throw ChecksumMismatchException(expectedSha256, actualSha256)
            }

            if (destinationFile.exists()) destinationFile.delete()
            if (!tempFile.renameTo(destinationFile)) {
                tempFile.inputStream().use { input ->
                    destinationFile.outputStream().use { output -> input.copyTo(output) }
                }
                tempFile.delete()
            }
        }

        destinationFile
    }

    /**
     * Reconstructs the target APK using bspatch from the installed base APK and the downloaded patch.
     */
    suspend fun applyDeltaPatch(
        patchFile: File,
        targetApkFile: File,
        expectedTargetSha256: String? = null,
        onProgress: ((bytesWritten: Long, totalBytes: Long) -> Unit)? = null,
    ): String = withContext(Dispatchers.IO) {
        val baseApk = getInstalledBaseApkFile()
        BspatchEngine.patch(
            baseApkFile = baseApk,
            patchFile = patchFile,
            targetApkFile = targetApkFile,
            expectedTargetSha256 = expectedTargetSha256,
            onProgress = onProgress,
        )
    }

    /**
     * Sequentially downloads intermediate patches, verifies patch sha256, applies bspatch,
     * and verifies step APK sha256 up to the final target APK.
     */
    suspend fun applyDeltaPatchChain(
        chain: List<PatchStep>,
        finalTargetApkFile: File,
        onProgress: ((stepIndex: Int, totalSteps: Int, stepBytesWritten: Long, stepTotalBytes: Long) -> Unit)? = null,
    ): String = withContext(Dispatchers.IO) {
        require(chain.isNotEmpty()) { "Patch chain cannot be empty" }

        val updatesDir = getUpdatesDir()
        var currentBaseApk = getInstalledBaseApkFile()
        require(currentBaseApk.exists()) { "Base APK does not exist: ${currentBaseApk.absolutePath}" }

        val intermediateFiles = mutableListOf<File>()

        try {
            for (i in chain.indices) {
                val step = chain[i]
                val isFinalStep = (i == chain.lastIndex)

                // 1. Download patch file and verify patch SHA-256
                val patchFile = File(updatesDir, "chain-step-$i-${step.patchAsset.name}")
                intermediateFiles.add(patchFile)
                downloadAsset(
                    asset = step.patchAsset,
                    destinationFile = patchFile,
                    expectedSha256 = step.patchSha256.takeIf { it.isNotBlank() },
                )

                // 2. Output APK destination for this step
                val stepTargetApk = if (isFinalStep) {
                    finalTargetApkFile
                } else {
                    val tempApk = File(updatesDir, "chain-intermediate-$i-${step.toVersion}.apk")
                    intermediateFiles.add(tempApk)
                    tempApk
                }

                // 3. Apply bspatch
                val computedSha = BspatchEngine.patch(
                    baseApkFile = currentBaseApk,
                    patchFile = patchFile,
                    targetApkFile = stepTargetApk,
                    expectedTargetSha256 = step.expectedTargetSha256.takeIf { it.isNotBlank() },
                    onProgress = { written, total ->
                        onProgress?.invoke(i + 1, chain.size, written, total)
                    },
                )

                // 4. Verify step APK SHA-256
                if (step.expectedTargetSha256.isNotBlank() && !step.expectedTargetSha256.equals(computedSha, ignoreCase = true)) {
                    throw ChecksumMismatchException(step.expectedTargetSha256, computedSha)
                }

                // Advance base APK to the newly created intermediate target
                currentBaseApk = stepTargetApk
            }

            computeSha256(finalTargetApkFile)
        } finally {
            for (f in intermediateFiles) {
                if (f != finalTargetApkFile && f.exists()) {
                    runCatching { f.delete() }
                }
            }
        }
    }



    /**
     * Applies a developer-provided custom local patch file directly to the installed base APK.
     *
     * @param patchFile Local BSDIFF40 patch file.
     * @param targetApkFile Output destination for the reconstructed APK.
     * @param expectedTargetSha256 Optional expected SHA-256 hash of the reconstructed APK.
     * @param onProgress Optional callback receiving (bytesWritten, totalBytes).
     * @return Computed SHA-256 checksum of the target APK.
     */
    suspend fun applyLocalPatchFile(
        patchFile: File,
        targetApkFile: File,
        expectedTargetSha256: String? = null,
        onProgress: ((bytesWritten: Long, totalBytes: Long) -> Unit)? = null,
    ): String = withContext(Dispatchers.IO) {
        require(patchFile.exists()) { "Local patch file does not exist: ${patchFile.absolutePath}" }
        val baseApk = getInstalledBaseApkFile()
        require(baseApk.exists()) { "Installed base APK does not exist: ${baseApk.absolutePath}" }
        BspatchEngine.patch(
            baseApkFile = baseApk,
            patchFile = patchFile,
            targetApkFile = targetApkFile,
            expectedTargetSha256 = expectedTargetSha256,
            onProgress = onProgress,
        )
    }

    /**
     * Triggers the Android PackageInstaller with FileProvider to install the target APK.
     *
     * @return true if installation intent was started, false if permission to install unknown apps is required.
     */
    fun triggerInstall(apkFile: File): Boolean {
        require(apkFile.exists()) { "APK file does not exist: ${apkFile.absolutePath}" }

        // On Android 8.0+ (API 26), verify canRequestPackageInstalls
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (!context.packageManager.canRequestPackageInstalls()) {
                val manageIntent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                    data = Uri.parse("package:${context.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(manageIntent)
                return false
            }
        }

        val apkUri: Uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile,
        )

        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        context.startActivity(installIntent)
        return true
    }

    /**
     * Opens the Obtainium deep link to track/update Gaku-redone.
     * Falls back to Obtainium website or browser if Obtainium is not installed.
     */
    fun openInObtainium(): Boolean {
        val deepLinkIntent = Intent(Intent.ACTION_VIEW, Uri.parse(OBTAINIUM_DEEP_LINK)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(deepLinkIntent)
            true
        } catch (e: ActivityNotFoundException) {
            val fallbackIntent = Intent(Intent.ACTION_VIEW, Uri.parse(OBTAINIUM_INFO_URL)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(fallbackIntent)
            false
        }
    }

    fun getUpdatesDir(): File {
        val dir = File(context.cacheDir, "updates")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    // ---- Internal parsing helpers -------------------------------------------------------------

    fun fetchGitHubReleases(includePrereleases: Boolean = isPrereleaseChannelEnabled()): List<ReleaseInfo> {
        val listRequest = Request.Builder()
            .url(RELEASES_LIST_API_URL)
            .header("Accept", "application/vnd.github.v3+json")
            .header("User-Agent", "Gaku-Updater/${BuildConfig.VERSION_NAME}")
            .build()

        val listReleases = try {
            httpClient.newCall(listRequest).execute().use { response ->
                if (response.isSuccessful) {
                    val body = response.body?.string()
                    if (!body.isNullOrBlank()) {
                        parseGitHubReleases(body, includePrereleases)
                    } else emptyList()
                } else emptyList()
            }
        } catch (e: Exception) {
            emptyList()
        }

        if (listReleases.isNotEmpty()) return listReleases

        // Fallback to /releases/latest if list query was empty or rate-limited
        val latestRequest = Request.Builder()
            .url(RELEASES_API_URL)
            .header("Accept", "application/vnd.github.v3+json")
            .header("User-Agent", "Gaku-Updater/${BuildConfig.VERSION_NAME}")
            .build()

        val single = try {
            httpClient.newCall(latestRequest).execute().use { response ->
                if (!response.isSuccessful) null
                else {
                    val body = response.body?.string()
                    if (!body.isNullOrBlank()) parseGitHubReleaseJson(body) else null
                }
            }
        } catch (e: Exception) {
            null
        }

        return if (single != null) listOf(single) else emptyList()
    }

    private fun fetchLatestGitHubRelease(includePrereleases: Boolean = isPrereleaseChannelEnabled()): ReleaseInfo? {
        return fetchGitHubReleases(includePrereleases).firstOrNull()
    }

    private fun fetchFallbackManifestRelease(): ReleaseInfo? {
        val request = Request.Builder()
            .url(RAW_MANIFEST_URL)
            .header("User-Agent", "Gaku-Updater/${BuildConfig.VERSION_NAME}")
            .build()

        return try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body?.string() ?: return null
                val manifest = parseUpdateManifestJson(body) ?: return null
                ReleaseInfo(
                    tagName = "v${manifest.versionName}",
                    versionName = manifest.versionName,
                    versionCode = manifest.versionCode,
                    title = "Gaku v${manifest.versionName}",
                    body = manifest.releaseNotes ?: "Bug fixes and performance improvements.",
                    htmlUrl = manifest.releaseUrl ?: GITHUB_RELEASES_WEB_URL,
                    assets = emptyList(),
                )
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun fetchManifestFromAssets(assets: List<ReleaseAsset>): UpdateManifest? {
        val manifestAsset = assets.find { it.name.equals("update-manifest.json", ignoreCase = true) }
            ?: return null
        return try {
            val request = Request.Builder().url(manifestAsset.downloadUrl).build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) null
                else response.body?.string()?.let { parseUpdateManifestJson(it) }
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun fetchSha256SumsFromAssets(assets: List<ReleaseAsset>): Map<String, String> {
        val sumsAsset = assets.find { it.name.equals("SHA256SUMS.txt", ignoreCase = true) }
            ?: return emptyMap()
        return try {
            val request = Request.Builder().url(sumsAsset.downloadUrl).build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) emptyMap<String, String>()
                else response.body?.string()?.let { parseSha256Sums(it) } ?: emptyMap()
            }
        } catch (e: Exception) {
            emptyMap()
        }
    }

    private fun parseSha256Sums(content: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        content.lines().forEach { line ->
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size >= 2) {
                val hash = parts[0].trim().lowercase(Locale.US)
                val filename = parts[1].trim().removePrefix("*")
                if (hash.length == 64) {
                    map[filename] = hash
                }
            }
        }
        return map
    }

    private fun findMatchingApkAsset(assets: List<ReleaseAsset>, flavor: String, primaryAbi: String): ReleaseAsset? {
        val isHuawei = flavor.equals("huawei", ignoreCase = true)

        // 1. Exact match: Gaku-v*-{flavor}-{abi}.apk or Gaku-v*-{abi}.apk
        val exact = assets.find { asset ->
            val n = asset.name.lowercase(Locale.US)
            n.endsWith(".apk") &&
                (if (isHuawei) n.contains("huawei") else !n.contains("huawei")) &&
                n.contains(primaryAbi.lowercase(Locale.US))
        }
        if (exact != null) return exact

        // 2. Universal match
        if (!isHuawei) {
            val universal = assets.find { asset ->
                val n = asset.name.lowercase(Locale.US)
                n.endsWith(".apk") && !n.contains("huawei") && n.contains("universal")
            }
            if (universal != null) return universal
        }

        // 3. Any standard APK if non-huawei
        return if (!isHuawei) {
            assets.find { it.name.endsWith(".apk", ignoreCase = true) && !it.name.contains("huawei", ignoreCase = true) }
        } else null
    }

    fun splitTopLevelJsonObjects(jsonStr: String): List<String> = Companion.splitTopLevelJsonObjects(jsonStr)

    fun findMatchingPatchAsset(
        assets: List<ReleaseAsset>,
        flavor: String,
        primaryAbi: String,
        fromVersion: String,
    ): ReleaseAsset? {
        val isHuawei = flavor.equals("huawei", ignoreCase = true)
        val cleanFrom = fromVersion.removePrefix("v").lowercase(Locale.US)
        val baseFrom = cleanFrom.split("-arm")[0].split("-x86")[0].split("-uni")[0].split("-huawei")[0]

        return assets.find { asset ->
            val n = asset.name.lowercase(Locale.US)
            n.endsWith(".patch") &&
                (if (isHuawei) n.contains("huawei") else !n.contains("huawei")) &&
                (n.contains(primaryAbi.lowercase(Locale.US)) || (!isHuawei && n.contains("universal"))) &&
                (n.contains(cleanFrom) || n.contains(baseFrom) || n.contains("from-v$baseFrom") || n.contains("from-$baseFrom"))
        }
    }

    /**
     * Parses a GitHub release JSON object using native JSONObject with null safety.
     */
    fun parseGitHubReleaseJsonObject(obj: JSONObject): ReleaseInfo {
        val tag = obj.optString("tag_name", "").takeIf { it.isNotBlank() && it != "null" } ?: ""
        val title = obj.optString("name", "").takeIf { it.isNotBlank() && it != "null" } ?: tag
        val body = obj.optString("body", "").takeIf { it != "null" } ?: ""
        val htmlUrl = obj.optString("html_url", "").takeIf { it.isNotBlank() && it != "null" } ?: GITHUB_RELEASES_WEB_URL
        val publishedAt = obj.optString("published_at", "").takeIf { it.isNotBlank() && it != "null" }
        val isPrerelease = obj.optBoolean("prerelease", false)
        val isDraft = obj.optBoolean("draft", false)
        val author = obj.optJSONObject("author")?.optString("login", "")?.takeIf { it.isNotBlank() && it != "null" }

        val assets = mutableListOf<ReleaseAsset>()
        val jsonAssets = obj.optJSONArray("assets")
        if (jsonAssets != null) {
            for (i in 0 until jsonAssets.length()) {
                val a = jsonAssets.optJSONObject(i) ?: continue
                val name = a.optString("name", "").takeIf { it.isNotBlank() && it != "null" } ?: continue
                val downloadUrl = a.optString("browser_download_url", "").takeIf { it.isNotBlank() && it != "null" } ?: continue
                val size = a.optLong("size", 0L)
                val contentType = a.optString("content_type", "").takeIf { it.isNotBlank() && it != "null" }
                val uploader = a.optJSONObject("uploader")?.optString("login", "")?.takeIf { it.isNotBlank() && it != "null" }

                assets.add(
                    ReleaseAsset(
                        name = name,
                        downloadUrl = downloadUrl,
                        sizeBytes = size,
                        contentType = contentType,
                        uploader = uploader,
                    )
                )
            }
        }

        val versionName = tag.removePrefix("v").substringBefore("-huawei")
        val versionCode = parseVersionCodeFromTag(tag)

        return ReleaseInfo(
            tagName = tag,
            versionName = versionName,
            versionCode = versionCode,
            title = title,
            body = body,
            htmlUrl = htmlUrl,
            publishedAt = publishedAt,
            assets = assets,
            isPrerelease = isPrerelease,
            isDraft = isDraft,
            author = author,
        )
    }

    /**
     * Parses a GitHub Release JSON string into [ReleaseInfo] using native JSONObject with null-safety.
     */
    fun parseGitHubReleaseJson(jsonStr: String): ReleaseInfo {
        val trimmed = jsonStr.trim()
        val jsonObject = runCatching { JSONObject(trimmed) }.getOrNull()
        if (jsonObject != null && (jsonObject.has("tag_name") || jsonObject.has("name") || jsonObject.has("assets"))) {
            val parsed = parseGitHubReleaseJsonObject(jsonObject)
            if (parsed.tagName.isNotEmpty() || parsed.versionName.isNotEmpty()) {
                return parsed
            }
        }
        return parseGitHubReleaseJsonFallback(trimmed)
    }

    /**
     * Fallback parser for host JVM unit test environments where android.jar stubs return empty strings.
     */
    private fun parseGitHubReleaseJsonFallback(jsonStr: String): ReleaseInfo {
        val tag = Regex("\"tag_name\"\\s*:\\s*\"([^\"]+)\"").find(jsonStr)?.groupValues?.get(1) ?: ""
        val title = Regex("\"name\"\\s*:\\s*\"([^\"]+)\"").find(jsonStr)?.groupValues?.get(1) ?: tag
        val body = Regex("\"body\"\\s*:\\s*\"([^\"]+)\"").find(jsonStr)?.groupValues?.get(1) ?: ""
        val htmlUrl = Regex("\"html_url\"\\s*:\\s*\"([^\"]+)\"").find(jsonStr)?.groupValues?.get(1) ?: GITHUB_RELEASES_WEB_URL
        val publishedAt = Regex("\"published_at\"\\s*:\\s*\"([^\"]+)\"").find(jsonStr)?.groupValues?.get(1)
        val isPrerelease = Regex("\"prerelease\"\\s*:\\s*(true|false)").find(jsonStr)?.groupValues?.get(1)?.toBoolean() ?: false
        val isDraft = Regex("\"draft\"\\s*:\\s*(true|false)").find(jsonStr)?.groupValues?.get(1)?.toBoolean() ?: false
        val author = Regex("\"author\"\\s*:\\s*\\{[^}]*\"login\"\\s*:\\s*\"([^\"]+)\"").find(jsonStr)?.groupValues?.get(1)

        val assets = mutableListOf<ReleaseAsset>()
        val assetsArrayStr = extractAssetsJsonArray(jsonStr)
        val assetBlocks = if (assetsArrayStr != null) {
            splitTopLevelJsonObjects(assetsArrayStr)
        } else emptyList()

        for (b in assetBlocks) {
            val name = Regex("\"name\"\\s*:\\s*\"([^\"]+)\"").find(b)?.groupValues?.get(1) ?: continue
            val url = Regex("\"browser_download_url\"\\s*:\\s*\"([^\"]+)\"").find(b)?.groupValues?.get(1) ?: continue
            val size = Regex("\"size\"\\s*:\\s*(\\d+)").find(b)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val ct = Regex("\"content_type\"\\s*:\\s*\"([^\"]+)\"").find(b)?.groupValues?.get(1)
            val uploader = Regex("\"uploader\"\\s*:\\s*\\{[^}]*\"login\"\\s*:\\s*\"([^\"]+)\"").find(b)?.groupValues?.get(1)
            assets.add(ReleaseAsset(name, url, size, ct, uploader))
        }

        val versionName = tag.removePrefix("v").substringBefore("-huawei")
        val versionCode = parseVersionCodeFromTag(tag)

        return ReleaseInfo(
            tagName = tag,
            versionName = versionName,
            versionCode = versionCode,
            title = title,
            body = body,
            htmlUrl = htmlUrl,
            publishedAt = publishedAt,
            assets = assets,
            isPrerelease = isPrerelease,
            isDraft = isDraft,
            author = author,
        )
    }

    private fun extractAssetsJsonArray(jsonStr: String): String? {
        val assetsIdx = jsonStr.indexOf("\"assets\"")
        if (assetsIdx == -1) return null
        val arrayStart = jsonStr.indexOf('[', assetsIdx)
        if (arrayStart == -1) return null
        var depth = 0
        var inString = false
        var escape = false
        for (i in arrayStart until jsonStr.length) {
            val c = jsonStr[i]
            if (escape) {
                escape = false
                continue
            }
            if (c == '\\' && inString) {
                escape = true
                continue
            }
            if (c == '"') {
                inString = !inString
                continue
            }
            if (!inString) {
                if (c == '[') depth++
                else if (c == ']') {
                    depth--
                    if (depth == 0) return jsonStr.substring(arrayStart, i + 1)
                }
            }
        }
        return null
    }

    /**
     * Parses a list of releases from a JSON array using native JSONArray and bracket-depth fallback.
     */
    fun parseGitHubReleases(jsonStr: String, includePrereleases: Boolean = true): List<ReleaseInfo> {
        val trimmed = jsonStr.trim()
        val result = mutableListOf<ReleaseInfo>()

        // 1. Try native JSONArray
        if (trimmed.startsWith("[")) {
            val arr = runCatching { JSONArray(trimmed) }.getOrNull()
            if (arr != null && arr.length() > 0) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val isDraft = obj.optBoolean("draft", false)
                    val isPrerelease = obj.optBoolean("prerelease", false)
                    if (isDraft) continue
                    if (!includePrereleases && isPrerelease) continue
                    val release = parseGitHubReleaseJsonObject(obj)
                    if (release.tagName.isNotEmpty() || release.versionName.isNotEmpty()) {
                        result.add(release)
                    }
                }
                if (result.isNotEmpty()) return result
            }
        }

        // 2. Safe fallback/splitter using bracket-depth counting scanner
        val blocks = splitTopLevelJsonObjects(trimmed)
        for (block in blocks) {
            val rel = parseGitHubReleaseJson(block)
            if (rel.isDraft) continue
            if (!includePrereleases && rel.isPrerelease) continue
            if (rel.tagName.isNotEmpty() || rel.versionName.isNotEmpty()) {
                result.add(rel)
            }
        }

        return result
    }

    fun parseGitHubReleasesListJson(jsonStr: String, includePrereleases: Boolean): ReleaseInfo? {
        return parseGitHubReleases(jsonStr, includePrereleases).firstOrNull()
    }

    /**
     * Resolves the shortest patch chain from [startVersion] to [targetVersion] using Breadth-First Search (BFS).
     * Searches across available manifests and GitHub Releases.
     *
     * @param startVersion Current installed version (e.g. "3.0.0-alpha2").
     * @param targetVersion Target release version (e.g. "3.0.0-alpha5").
     * @param releases List of available releases.
     * @param manifests Optional list of parsed update manifests.
     * @param flavor App flavor ("standard" or "huawei").
     * @param abi Device ABI architecture (e.g. "arm64-v8a", "universal").
     * @param sha256Map Map of asset filenames to SHA-256 hashes.
     * @param baseSha256 Optional SHA-256 checksum of the installed base APK; if provided, first-hop
     *   manifest edges whose non-blank `fromSha256` disagrees with this checksum are skipped.
     * @return Ordered list of [PatchStep]s from start to target, or null if no valid path exists.
     */
    fun resolveMultiHopPatchChain(
        startVersion: String,
        targetVersion: String,
        releases: List<ReleaseInfo> = emptyList(),
        manifests: List<UpdateManifest> = emptyList(),
        flavor: String = BuildConfig.FLAVOR,
        abi: String = getDevicePrimaryAbi(),
        sha256Map: Map<String, String> = emptyMap(),
        baseSha256: String? = null,
    ): List<PatchStep>? {
        val start = normalizeVersion(startVersion)
        val target = normalizeVersion(targetVersion)

        if (start.isBlank() || target.isBlank()) return null
        if (start.equals(target, ignoreCase = true)) return emptyList()

        val isHuawei = flavor.equals("huawei", ignoreCase = true)
        val edges = mutableListOf<PatchEdge>()
        val normalizedBaseSha = baseSha256?.trim()?.takeIf { it.isNotEmpty() }
        val rejectedFirstHopPatchNames = mutableSetOf<String>()

        // 1. Extract edges from manifests
        for (manifest in manifests) {
            val toVer = normalizeVersion(manifest.versionName)
            for (pkg in manifest.packages) {
                val flavorMatch = pkg.flavor.equals(flavor, ignoreCase = true)
                val exactHashFirstHop = normalizedBaseSha != null && pkg.patches.any {
                    normalizeVersion(it.fromVersion).equals(start, ignoreCase = true) &&
                        it.fromSha256.isNotBlank() &&
                        it.fromSha256.equals(normalizedBaseSha, ignoreCase = true)
                }
                val abiMatch = exactHashFirstHop || pkg.abi.equals(abi, ignoreCase = true) || pkg.abi.equals("universal", ignoreCase = true)
                if (!flavorMatch || !abiMatch) continue

                for (patch in pkg.patches) {
                    val fromVer = normalizeVersion(patch.fromVersion)
                    if (fromVer.isBlank() || toVer.isBlank() || fromVer.equals(toVer, ignoreCase = true)) continue

                    // On the first hop from the installed version, skip manifest patches whose
                    // declared base checksum does not match the installed base APK.
                    if (fromVer.equals(start, ignoreCase = true) &&
                        normalizedBaseSha != null &&
                        patch.fromSha256.isNotBlank() &&
                        !patch.fromSha256.equals(normalizedBaseSha, ignoreCase = true)
                    ) {
                        rejectedFirstHopPatchNames.add(patch.patchName.lowercase(Locale.US))
                        continue
                    }

                    val asset = ReleaseAsset(
                        name = patch.patchName,
                        downloadUrl = patch.patchUrl,
                        sizeBytes = patch.patchSizeBytes,
                        contentType = "application/octet-stream",
                    )
                    val step = PatchStep(
                        fromVersion = patch.fromVersion,
                        toVersion = manifest.versionName,
                        patchAsset = asset,
                        patchSha256 = patch.patchSha256,
                        expectedTargetSha256 = pkg.apkSha256,
                    )
                    edges.add(PatchEdge(fromVer, toVer, step))
                }
            }
        }

        // 2. Extract edges from releases
        for (release in releases) {
            val toVer = normalizeVersion(release.versionName)
            val targetApk = findMatchingApkAsset(release.assets, flavor, abi)
            val expectedApkSha = (if (targetApk != null) sha256Map[targetApk.name] else null) ?: ""

            for (asset in release.assets) {
                val n = asset.name.lowercase(Locale.US)
                if (!n.endsWith(".patch")) continue
                if (isHuawei != n.contains("huawei")) continue
                if (!n.contains(abi.lowercase(Locale.US)) && (isHuawei || !n.contains("universal"))) continue

                val fromVerRaw = extractFromVersionFromPatchName(asset.name) ?: continue
                val fromVer = normalizeVersion(fromVerRaw)
                if (fromVer.isBlank() || toVer.isBlank() || fromVer.equals(toVer, ignoreCase = true)) continue
                if (fromVer.equals(start, ignoreCase = true) && rejectedFirstHopPatchNames.contains(n)) continue

                val patchSha = sha256Map[asset.name] ?: ""
                val step = PatchStep(
                    fromVersion = fromVerRaw,
                    toVersion = release.versionName,
                    patchAsset = asset,
                    patchSha256 = patchSha,
                    expectedTargetSha256 = expectedApkSha,
                )
                edges.add(PatchEdge(fromVer, toVer, step))
            }
        }

        // Build adjacency map: fromVersion -> List<PatchEdge>
        val adjacencyMap = mutableMapOf<String, MutableList<PatchEdge>>()
        for (edge in edges) {
            adjacencyMap.getOrPut(edge.from) { mutableListOf() }.add(edge)
        }

        // Sort edges by patch size ascending so smaller patches are preferred
        for (list in adjacencyMap.values) {
            list.sortBy { it.step.patchAsset.sizeBytes }
        }

        // BFS traversal
        val visited = mutableSetOf<String>(start)
        val queue = ArrayDeque<Pair<String, List<PatchStep>>>()
        queue.add(start to emptyList())

        while (queue.isNotEmpty()) {
            val (current, currentPath) = queue.removeFirst()
            if (current.equals(target, ignoreCase = true)) {
                return currentPath
            }

            val outgoing = adjacencyMap[current] ?: emptyList()
            for (edge in outgoing) {
                if (!visited.contains(edge.to)) {
                    visited.add(edge.to)
                    val newPath = currentPath + edge.step
                    if (edge.to.equals(target, ignoreCase = true)) {
                        return newPath
                    }
                    queue.add(edge.to to newPath)
                }
            }
        }

        return null
    }

    fun resolveMultiHopPatchChain(
        startVersion: String,
        targetVersion: String,
        releases: List<ReleaseInfo>,
        flavor: String,
        abi: String,
        sha256Map: Map<String, String>,
    ): List<PatchStep>? = resolveMultiHopPatchChain(
        startVersion = startVersion,
        targetVersion = targetVersion,
        releases = releases,
        manifests = emptyList(),
        flavor = flavor,
        abi = abi,
        sha256Map = sha256Map,
    )

    fun resolveMultiHopPatchChain(
        startVersion: String,
        targetVersion: String,
        manifests: List<UpdateManifest>,
        flavor: String = BuildConfig.FLAVOR,
        abi: String = getDevicePrimaryAbi(),
    ): List<PatchStep>? = resolveMultiHopPatchChain(
        startVersion = startVersion,
        targetVersion = targetVersion,
        releases = emptyList(),
        manifests = manifests,
        flavor = flavor,
        abi = abi,
        sha256Map = emptyMap(),
    )

    fun extractFromVersionFromPatchName(name: String): String? {
        val lower = name.lowercase(Locale.US)
        val match = Regex("""(?:^|[-_])from[-_]v?([0-9a-zA-Z.\-_]+?)(?:-(?:arm|x86|uni|huawei)|\.patch)""", RegexOption.IGNORE_CASE)
            .find(lower)
        if (match != null) {
            val raw = match.groupValues[1]
            val clean = raw.split("-arm")[0].split("-x86")[0].split("-uni")[0].split("-huawei")[0]
            if (clean.isNotBlank()) return clean
        }
        val fallback = Regex("""from[-_]v?([0-9a-zA-Z._]+)""", RegexOption.IGNORE_CASE).find(lower)
        return fallback?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
    }

    fun normalizeVersion(version: String): String {
        return version.trim()
            .removePrefix("v")
            .removePrefix("V")
            .lowercase(Locale.US)
            .split("-arm")[0]
            .split("-x86")[0]
            .split("-uni")[0]
            .split("-huawei")[0]
            .trim()
    }

    private data class PatchEdge(
        val from: String,
        val to: String,
        val step: PatchStep,
    )

    private fun parseUpdateManifestJson(jsonStr: String): UpdateManifest? {
        val trimmed = jsonStr.trim()
        val nativeParsed = try {
            val root = JSONObject(trimmed)
            val versionName = root.optString("versionName", "")
            if (versionName.isNullOrBlank()) {
                null
            } else {
                val versionCode = root.optInt("versionCode", 0)
                val releaseNotes = root.optString("releaseNotes", "").takeIf { it.isNotEmpty() }
                val releaseUrl = root.optString("releaseUrl", "").takeIf { it.isNotEmpty() }

                val packagesArray = root.optJSONArray("packages") ?: JSONArray()
                val packages = mutableListOf<ManifestPackage>()
                for (i in 0 until packagesArray.length()) {
                    val p = packagesArray.getJSONObject(i)
                    val patchesArray = p.optJSONArray("patches") ?: JSONArray()
                    val patches = mutableListOf<ManifestPatch>()
                    for (j in 0 until patchesArray.length()) {
                        val patchObj = patchesArray.getJSONObject(j)
                        patches.add(
                            ManifestPatch(
                                fromVersion = patchObj.getString("fromVersion"),
                                fromSha256 = patchObj.optString("fromSha256", ""),
                                patchName = patchObj.getString("patchName"),
                                patchUrl = patchObj.getString("patchUrl"),
                                patchSha256 = patchObj.optString("patchSha256", ""),
                                patchSizeBytes = patchObj.optLong("patchSizeBytes", 0L),
                            )
                        )
                    }
                    packages.add(
                        ManifestPackage(
                            flavor = p.getString("flavor"),
                            abi = p.getString("abi"),
                            apkName = p.getString("apkName"),
                            apkUrl = p.getString("apkUrl"),
                            apkSha256 = p.optString("apkSha256", ""),
                            apkSizeBytes = p.optLong("apkSizeBytes", 0L),
                            patches = patches,
                        )
                    )
                }

                UpdateManifest(
                    versionName = versionName,
                    versionCode = versionCode,
                    releaseNotes = releaseNotes,
                    releaseUrl = releaseUrl,
                    packages = packages,
                )
            }
        } catch (_: Exception) {
            null
        }
        return nativeParsed ?: parseUpdateManifestJsonFallback(trimmed)
    }

    /**
     * Bracket-depth JSON fallback for host JVM unit test environments where android.jar stubs
     * return empty values from org.json.JSONObject.
     */
    private fun parseUpdateManifestJsonFallback(jsonStr: String): UpdateManifest? {
        val versionName = extractDirectJsonValue(jsonStr, "versionName")?.takeIf { it.isNotBlank() } ?: return null
        val versionCode = extractDirectJsonValue(jsonStr, "versionCode")?.toIntOrNull() ?: 0
        val releaseNotes = extractDirectJsonValue(jsonStr, "releaseNotes")?.takeIf { it.isNotEmpty() }
        val releaseUrl = extractDirectJsonValue(jsonStr, "releaseUrl")?.takeIf { it.isNotEmpty() }

        val packages = mutableListOf<ManifestPackage>()
        val packagesArrayStr = extractDirectJsonValue(jsonStr, "packages")
        if (packagesArrayStr != null) {
            for (pkgBlock in splitTopLevelJsonObjects(packagesArrayStr)) {
                val flavor = extractDirectJsonValue(pkgBlock, "flavor") ?: continue
                val abi = extractDirectJsonValue(pkgBlock, "abi") ?: continue
                val apkName = extractDirectJsonValue(pkgBlock, "apkName") ?: continue
                val apkUrl = extractDirectJsonValue(pkgBlock, "apkUrl") ?: continue
                val apkSha256 = extractDirectJsonValue(pkgBlock, "apkSha256") ?: ""
                val apkSizeBytes = extractDirectJsonValue(pkgBlock, "apkSizeBytes")?.toLongOrNull() ?: 0L

                val patches = mutableListOf<ManifestPatch>()
                val patchesArrayStr = extractDirectJsonValue(pkgBlock, "patches")
                if (patchesArrayStr != null) {
                    for (patchBlock in splitTopLevelJsonObjects(patchesArrayStr)) {
                        val fromVersion = extractDirectJsonValue(patchBlock, "fromVersion") ?: continue
                        val fromSha256 = extractDirectJsonValue(patchBlock, "fromSha256") ?: ""
                        val patchName = extractDirectJsonValue(patchBlock, "patchName") ?: continue
                        val patchUrl = extractDirectJsonValue(patchBlock, "patchUrl") ?: continue
                        val patchSha256 = extractDirectJsonValue(patchBlock, "patchSha256") ?: ""
                        val patchSizeBytes = extractDirectJsonValue(patchBlock, "patchSizeBytes")?.toLongOrNull() ?: 0L
                        patches.add(
                            ManifestPatch(
                                fromVersion = fromVersion,
                                fromSha256 = fromSha256,
                                patchName = patchName,
                                patchUrl = patchUrl,
                                patchSha256 = patchSha256,
                                patchSizeBytes = patchSizeBytes,
                            )
                        )
                    }
                }
                packages.add(
                    ManifestPackage(
                        flavor = flavor,
                        abi = abi,
                        apkName = apkName,
                        apkUrl = apkUrl,
                        apkSha256 = apkSha256,
                        apkSizeBytes = apkSizeBytes,
                        patches = patches,
                    )
                )
            }
        }

        return UpdateManifest(
            versionName = versionName,
            versionCode = versionCode,
            releaseNotes = releaseNotes,
            releaseUrl = releaseUrl,
            packages = packages,
        )
    }

    private fun extractDirectJsonValue(objStr: String, fieldName: String): String? {
        val target = "\"$fieldName\""
        var depth = 0
        var arrayDepth = 0
        var inString = false
        var escape = false
        var i = 0
        val n = objStr.length
        while (i < n) {
            val c = objStr[i]
            if (escape) {
                escape = false
                i++
                continue
            }
            if (inString) {
                if (c == '\\') escape = true
                else if (c == '"') inString = false
                i++
                continue
            }
            when (c) {
                '{' -> depth++
                '}' -> depth--
                '[' -> arrayDepth++
                ']' -> arrayDepth--
                '"' -> {
                    if (depth == 1 && arrayDepth == 0 && objStr.startsWith(target, i)) {
                        var j = i + target.length
                        while (j < n && objStr[j].isWhitespace()) j++
                        if (j < n && objStr[j] == ':') {
                            j++
                            while (j < n && objStr[j].isWhitespace()) j++
                            if (j >= n) return null
                            return when (objStr[j]) {
                                '"' -> {
                                    val sb = StringBuilder()
                                    j++
                                    while (j < n) {
                                        val sc = objStr[j]
                                        if (sc == '\\' && j + 1 < n) {
                                            when (val esc = objStr[j + 1]) {
                                                'n' -> sb.append('\n')
                                                'r' -> sb.append('\r')
                                                't' -> sb.append('\t')
                                                else -> sb.append(esc)
                                            }
                                            j += 2
                                        } else if (sc == '"') {
                                            break
                                        } else {
                                            sb.append(sc)
                                            j++
                                        }
                                    }
                                    sb.toString()
                                }
                                '[' -> {
                                    val start = j
                                    var bDepth = 0
                                    var sIn = false
                                    var sEsc = false
                                    while (j < n) {
                                        val ac = objStr[j]
                                        if (sEsc) {
                                            sEsc = false
                                        } else if (sIn) {
                                            if (ac == '\\') sEsc = true else if (ac == '"') sIn = false
                                        } else {
                                            if (ac == '"') sIn = true
                                            else if (ac == '[') bDepth++
                                            else if (ac == ']') {
                                                bDepth--
                                                if (bDepth == 0) return objStr.substring(start, j + 1)
                                            }
                                        }
                                        j++
                                    }
                                    null
                                }
                                else -> {
                                    val start = j
                                    while (j < n && objStr[j] != ',' && objStr[j] != '}' && !objStr[j].isWhitespace()) j++
                                    objStr.substring(start, j).takeIf { it != "null" }
                                }
                            }
                        }
                    }
                    inString = true
                }
            }
            i++
        }
        return null
    }

    fun isVersionNewer(newVer: String, currentVer: String, newCode: Int = 0, currentCode: Int = 0): Boolean {
        val cleanNew = newVer.removePrefix("v").removePrefix("V").trim()
        val cleanCur = currentVer.removePrefix("v").removePrefix("V").trim()
        if (cleanNew.equals(cleanCur, ignoreCase = true)) return false

        // Nightly handling (e.g. nightly-20261225 or nightly-YYYYMMDD-HHMM)
        val isNewNightly = cleanNew.contains("nightly", ignoreCase = true)
        val isCurNightly = cleanCur.contains("nightly", ignoreCase = true)
        if (isNewNightly && isCurNightly) {
            val dateNew = Regex("\\d{8,}").find(cleanNew)?.value ?: ""
            val dateCur = Regex("\\d{8,}").find(cleanCur)?.value ?: ""
            if (dateNew.isNotEmpty() && dateCur.isNotEmpty()) {
                return dateNew > dateCur
            }
            return cleanNew > cleanCur
        }
        if (isNewNightly && !isCurNightly) return true
        if (!isNewNightly && isCurNightly) return false

        // Core semver comparison: compare core major.minor.patch
        val newParts = cleanNew.substringBefore("-").split(".").mapNotNull { it.toIntOrNull() }
        val curParts = cleanCur.substringBefore("-").split(".").mapNotNull { it.toIntOrNull() }

        val maxLen = maxOf(newParts.size, curParts.size)
        for (i in 0 until maxLen) {
            val n = newParts.getOrElse(i) { 0 }
            val c = curParts.getOrElse(i) { 0 }
            if (n != c) return n > c
        }

        // Core semver matches: compare pre-release suffixes (e.g. alpha5 vs alpha4, beta1 vs alpha5, stable vs alpha)
        val newSuffix = cleanNew.substringAfter("-", "")
        val curSuffix = cleanCur.substringAfter("-", "")

        if (newSuffix.isEmpty() && curSuffix.isNotEmpty()) return true
        if (newSuffix.isNotEmpty() && curSuffix.isEmpty()) return false

        val newSuffixNum = Regex("\\d+").find(newSuffix)?.value?.toIntOrNull()
        val curSuffixNum = Regex("\\d+").find(curSuffix)?.value?.toIntOrNull()
        val newSuffixType = newSuffix.filter { it.isLetter() }.lowercase(Locale.US)
        val curSuffixType = curSuffix.filter { it.isLetter() }.lowercase(Locale.US)

        if (newSuffixType == curSuffixType && newSuffixNum != null && curSuffixNum != null) {
            return newSuffixNum > curSuffixNum
        }

        val typeRank = mapOf("alpha" to 1, "beta" to 2, "rc" to 3)
        val newRank = typeRank[newSuffixType] ?: 0
        val curRank = typeRank[curSuffixType] ?: 0
        if (newRank != curRank) {
            return newRank > curRank
        }

        // Fallback to version codes if on the same scale
        val sameScale = (newCode < 10000 && currentCode < 10000) || (newCode >= 10000 && currentCode >= 10000)
        if (sameScale && newCode > 0 && currentCode > 0 && newCode != currentCode) {
            return newCode > currentCode
        }

        return cleanNew > cleanCur
    }

    fun parseVersionCodeFromTag(tag: String): Int {
        val numbers = Regex("\\d+").findAll(tag).map { it.value.toIntOrNull() ?: 0 }.toList()
        if (numbers.size >= 4) {
            return numbers[0] * 10000 + numbers[1] * 1000 + numbers[2] * 100 + numbers[3]
        }
        if (numbers.size >= 3) {
            return numbers[0] * 10000 + numbers[1] * 100 + numbers[2]
        }
        return 0
    }

    private fun getDevicePrimaryAbi(): String {
        return Build.SUPPORTED_ABIS?.firstOrNull() ?: "universal"
    }

    private fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
