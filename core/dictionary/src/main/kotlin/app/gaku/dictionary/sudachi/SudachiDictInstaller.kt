package app.gaku.dictionary.sudachi

import android.content.Context
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlin.coroutines.cancellation.CancellationException

/**
 * Downloads and installs SudachiDict "small" (Apache-2.0, https://github.com/WorksApplications/SudachiDict).
 *
 * The download is untrusted: its byte size and SHA-256 must equal the pinned release values before anything is unpacked,
 * and only the known file names are extracted, to fixed destinations (entry paths are never used as paths), with size caps.
 */
class SudachiDictInstaller(private val context: Context) {

    val dir: File get() = File(context.filesDir, "sudachi")
    val dicFile: File get() = File(dir, "system_small.dic")
    private val versionFile: File get() = File(dir, "dict.version")

    val isInstalled: Boolean get() = dicFile.isFile && dicFile.length() > 0 && versionFile.isFile

    val installedVersion: String? get() = versionFile.takeIf { it.isFile }?.readText()?.trim()

    val installedBytes: Long get() = if (dicFile.isFile) dicFile.length() else 0L

    /** [onProgress] gets (bytesDone, bytesTotal, phase). Blocking; call on Dispatchers.IO. [isCancelled] aborts. */
    fun install(onProgress: (Long, Long, String) -> Unit, isCancelled: () -> Boolean = { false }) {
        dir.mkdirs()
        val zip = File(context.cacheDir, "sudachi-dict.zip.part")
        try {
            download(zip, onProgress, isCancelled)
            onProgress(DOWNLOAD_BYTES, DOWNLOAD_BYTES, "Verifying")
            val sha = sha256(zip)
            if (zip.length() != DOWNLOAD_BYTES || !sha.equals(DOWNLOAD_SHA256, ignoreCase = true)) {
                throw IOException("download failed verification (size ${zip.length()}, sha256 $sha)")
            }
            unpack(zip, onProgress, isCancelled)
            versionFile.writeText(VERSION)
        } finally {
            zip.delete()
        }
    }

    private fun download(dest: File, onProgress: (Long, Long, String) -> Unit, isCancelled: () -> Boolean) {
        var url = URL(DOWNLOAD_URL)
        var conn: HttpURLConnection
        var redirects = 0
        while (true) { // follow GitHub's redirect to its CDN (https only)
            conn = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false; connectTimeout = 20_000; readTimeout = 30_000
                setRequestProperty("User-Agent", "Gaku")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val next = conn.getHeaderField("Location") ?: throw IOException("redirect without location")
                conn.disconnect()
                url = URL(url, next)
                if (url.protocol != "https" || ++redirects > 5) throw IOException("refusing redirect to $url")
                continue
            }
            if (code != 200) throw IOException("HTTP $code")
            break
        }
        try {
            val declared = conn.contentLengthLong
            if (declared > 0 && declared != DOWNLOAD_BYTES) throw IOException("unexpected size $declared")
            conn.inputStream.use { input ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(1 shl 16)
                    var done = 0L
                    var lastReport = 0L
                    while (true) {
                        if (isCancelled()) throw CancellationException("cancelled")
                        val n = input.read(buf)
                        if (n < 0) break
                        done += n
                        if (done > DOWNLOAD_BYTES) throw IOException("download larger than expected")
                        out.write(buf, 0, n)
                        if (done - lastReport > 256 * 1024) { lastReport = done; onProgress(done, DOWNLOAD_BYTES, "Downloading") }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun unpack(zip: File, onProgress: (Long, Long, String) -> Unit, isCancelled: () -> Boolean) {
        val tmp = File(dir, "system_small.dic.tmp")
        var found = false
        ZipInputStream(zip.inputStream().buffered()).use { zin ->
            while (true) {
                val e = zin.nextEntry ?: break
                if (e.isDirectory) continue
                // Only the base name is inspected; the destination is fixed, so "../" entries can't escape.
                val base = e.name.substringAfterLast('/').substringAfterLast('\\')
                val (dest, cap) = when (base) {
                    "system_small.dic" -> tmp to MAX_DIC_BYTES
                    "LEGAL" -> File(dir, "LEGAL.txt") to 1_000_000L
                    "LICENSE-2.0.txt" -> File(dir, "LICENSE-2.0.txt") to 1_000_000L
                    else -> continue
                }
                dest.outputStream().use { out ->
                    val buf = ByteArray(1 shl 16)
                    var done = 0L
                    while (true) {
                        if (isCancelled()) throw CancellationException("cancelled")
                        val n = zin.read(buf)
                        if (n < 0) break
                        done += n
                        if (done > cap) throw IOException("$base exceeds $cap bytes")
                        out.write(buf, 0, n)
                        if (dest === tmp && done % (4 shl 20) < buf.size) onProgress(done, EXPECTED_DIC_BYTES, "Unpacking")
                    }
                }
                if (dest === tmp) found = true
            }
        }
        if (!found || tmp.length() < 1_000_000) { tmp.delete(); throw IOException("system_small.dic missing from archive") }
        dicFile.delete()
        if (!tmp.renameTo(dicFile)) { tmp.delete(); throw IOException("could not install dictionary") }
    }

    fun remove() {
        dir.listFiles()?.forEach { if (it.name != "res") it.delete() }
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i -> val buf = ByteArray(1 shl 16); while (true) { val n = i.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val VERSION = "20261015-small"
        const val DOWNLOAD_URL =
            "https://github.com/WorksApplications/SudachiDict/releases/download/v20261015/sudachi-dictionary-20261015-small.zip"
        /** From the GitHub release asset metadata (size + sha256 digest). */
        const val DOWNLOAD_BYTES = 42_483_462L
        const val DOWNLOAD_SHA256 = "91134373add92680278281b64bd92952faf2a685c8d05db7e727d0f9ffbd09f5"
        const val EXPECTED_DIC_BYTES = 115_306_595L
        private const val MAX_DIC_BYTES = 400L shl 20
    }
}
