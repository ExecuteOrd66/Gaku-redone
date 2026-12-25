package app.gaku.updater

import java.io.File

/**
 * Metadata for a GitHub Release or update manifest.
 */
data class ReleaseInfo(
    val tagName: String,
    val versionName: String,
    val versionCode: Int,
    val title: String,
    val body: String,
    val htmlUrl: String,
    val publishedAt: String? = null,
    val assets: List<ReleaseAsset> = emptyList(),
    val isPrerelease: Boolean = false,
    val isDraft: Boolean = false,
    val author: String? = null,
)

/**
 * A downloadable asset attached to a release.
 */
data class ReleaseAsset(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long,
    val contentType: String? = null,
    val uploader: String? = null,
)

/**
 * Result of an update check.
 */
data class UpdateCheckResult(
    val isUpdateAvailable: Boolean,
    val currentVersionName: String,
    val currentVersionCode: Int,
    val latestVersionName: String,
    val latestVersionCode: Int,
    val releaseTitle: String,
    val releaseNotes: String,
    val releaseUrl: String,
    val targetApkAsset: ReleaseAsset?,
    val deltaPatchAsset: ReleaseAsset?,
    val canUseDelta: Boolean,
    val baseApkSha256: String,
    val targetApkSha256: String? = null,
    val patchSha256: String? = null,
    val fallbackReason: String? = null,
    val patchChain: List<PatchStep> = emptyList(),
)

/**
 * A single step in a sequential patch chain across intermediate releases.
 */
data class PatchStep(
    val fromVersion: String,
    val toVersion: String,
    val patchAsset: ReleaseAsset,
    val patchSha256: String,
    val expectedTargetSha256: String,
)

/**
 * Manifest format supported on GitHub Releases or static hosting.
 */
data class UpdateManifest(
    val versionName: String,
    val versionCode: Int,
    val releaseNotes: String? = null,
    val releaseUrl: String? = null,
    val packages: List<ManifestPackage> = emptyList(),
)

data class ManifestPackage(
    val flavor: String, // "standard" or "huawei"
    val abi: String,    // "arm64-v8a", "armeabi-v7a", "x86_64", "universal"
    val apkName: String,
    val apkUrl: String,
    val apkSha256: String,
    val apkSizeBytes: Long,
    val patches: List<ManifestPatch> = emptyList(),
)

data class ManifestPatch(
    val fromVersion: String,
    val fromSha256: String,
    val patchName: String,
    val patchUrl: String,
    val patchSha256: String,
    val patchSizeBytes: Long,
)

/**
 * State machine for the update flow in the UI.
 */
sealed interface UpdateState {
    object Idle : UpdateState
    object Checking : UpdateState
    data class Available(val result: UpdateCheckResult) : UpdateState
    data class UpToDate(val currentVersion: String) : UpdateState
    data class Downloading(val bytesDownloaded: Long, val totalBytes: Long, val isDelta: Boolean) : UpdateState
    data class Patching(val bytesWritten: Long, val totalBytes: Long) : UpdateState
    data class ReadyToInstall(val apkFile: File, val isDelta: Boolean, val sha256: String) : UpdateState
    data class Error(val message: String, val cause: Throwable? = null) : UpdateState
}
