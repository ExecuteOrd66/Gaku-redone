package app.gaku.updater

import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Locale

class PatchException(message: String, cause: Throwable? = null) : Exception(message, cause)
class ChecksumMismatchException(val expected: String, val actual: String) :
    Exception("SHA-256 verification failed! Expected: $expected, Actual: $actual")

/**
 * High-performance, streaming BSDIFF40 patch engine.
 * Reconstructs a target APK from a base APK and a BSDIFF40 delta patch file in O(1) memory.
 */
object BspatchEngine {

    private const val BSDIFF40_MAGIC = "BSDIFF40"
    private const val HEADER_SIZE = 32
    private const val CTRL_ENTRY_SIZE = 24
    private const val BUFFER_SIZE = 64 * 1024 // 64 KB streaming buffer

    /**
     * Applies [patchFile] to [baseApkFile] and writes the reconstructed APK to [targetApkFile].
     *
     * @param baseApkFile Base APK (e.g. currently installed APK).
     * @param patchFile Downloaded .patch file (BSDIFF40).
     * @param targetApkFile Output file for reconstructed APK.
     * @param expectedTargetSha256 Optional SHA-256 hash of the target APK to verify.
     * @param onProgress Optional callback receiving (bytesWritten, totalBytes).
     * @return The computed SHA-256 hex string of the reconstructed target APK.
     */
    @Throws(PatchException::class, ChecksumMismatchException::class)
    fun patch(
        baseApkFile: File,
        patchFile: File,
        targetApkFile: File,
        expectedTargetSha256: String? = null,
        onProgress: ((bytesWritten: Long, totalBytes: Long) -> Unit)? = null,
    ): String {
        require(baseApkFile.exists()) { "Base APK does not exist: ${baseApkFile.absolutePath}" }
        require(patchFile.exists()) { "Patch file does not exist: ${patchFile.absolutePath}" }

        // Read and validate 32-byte BSDIFF40 header
        val header = ByteArray(HEADER_SIZE)
        FileInputStream(patchFile).use { fis ->
            readFully(fis, header, 0, HEADER_SIZE)
        }

        val magic = String(header, 0, 8, Charsets.US_ASCII)
        if (magic != BSDIFF40_MAGIC) {
            throw PatchException("Invalid patch header magic: '$magic' (expected '$BSDIFF40_MAGIC')")
        }

        val ctrlLen = readOffT(header, 8)
        val diffLen = readOffT(header, 16)
        val newSize = readOffT(header, 24)

        if (ctrlLen < 0 || diffLen < 0 || newSize < 0) {
            throw PatchException("Corrupt patch header: negative lengths (ctrl=$ctrlLen, diff=$diffLen, newSize=$newSize)")
        }

        val diffOffset = HEADER_SIZE + ctrlLen
        val extraOffset = diffOffset + diffLen

        if (patchFile.length() < extraOffset) {
            throw PatchException("Patch file too short: length ${patchFile.length()} < expected extra block start $extraOffset")
        }

        val digest = MessageDigest.getInstance("SHA-256")
        val oldSize = baseApkFile.length()

        // Create parent directory for target APK if needed
        targetApkFile.parentFile?.mkdirs()
        val tempTarget = File(targetApkFile.parentFile, targetApkFile.name + ".tmp." + System.currentTimeMillis())

        try {
            RandomAccessFile(baseApkFile, "r").use { oldRaf ->
                // Open 3 independent streams into patch file
                val ctrlFis = FileInputStream(patchFile).apply { skipFully(HEADER_SIZE.toLong()) }
                val diffFis = FileInputStream(patchFile).apply { skipFully(diffOffset) }
                val extraFis = FileInputStream(patchFile).apply { skipFully(extraOffset) }

                val ctrlStream = BZip2CompressorInputStream(BufferedInputStream(BoundedInputStream(ctrlFis, ctrlLen), BUFFER_SIZE))
                val diffStream = BZip2CompressorInputStream(BufferedInputStream(BoundedInputStream(diffFis, diffLen), BUFFER_SIZE))
                val extraStream = BZip2CompressorInputStream(BufferedInputStream(extraFis, BUFFER_SIZE))

                try {
                    BufferedOutputStream(FileOutputStream(tempTarget), BUFFER_SIZE).use { outStream ->
                        var oldPos = 0L
                        var newPos = 0L
                        val ctrlBuf = ByteArray(CTRL_ENTRY_SIZE)
                        val oldBuf = ByteArray(BUFFER_SIZE)
                        val diffBuf = ByteArray(BUFFER_SIZE)
                        val extraBuf = ByteArray(BUFFER_SIZE)

                        while (newPos < newSize) {
                            readFully(ctrlStream, ctrlBuf, 0, CTRL_ENTRY_SIZE)
                            val x = readOffT(ctrlBuf, 0)
                            val y = readOffT(ctrlBuf, 8)
                            val z = readOffT(ctrlBuf, 16)

                            if (x < 0 || y < 0) {
                                throw PatchException("Corrupt patch: negative control values (x=$x, y=$y)")
                            }

                            if (newPos + x > newSize) {
                                throw PatchException("Corrupt patch: diff segment exceeds new size ($newPos + $x > $newSize)")
                            }

                            // 1. Read x bytes from diff block, add to old file bytes, write to new file
                            var xRemaining = x
                            while (xRemaining > 0) {
                                val chunk = minOf(xRemaining, BUFFER_SIZE.toLong()).toInt()
                                if (oldPos < 0 || oldPos + chunk > oldSize) {
                                    throw PatchException("Corrupt patch: old file offset out of bounds (pos=$oldPos, chunk=$chunk, oldSize=$oldSize)")
                                }
                                oldRaf.seek(oldPos)
                                readFully(oldRaf, oldBuf, 0, chunk)
                                readFully(diffStream, diffBuf, 0, chunk)

                                for (i in 0 until chunk) {
                                    oldBuf[i] = (oldBuf[i] + diffBuf[i]).toByte()
                                }

                                outStream.write(oldBuf, 0, chunk)
                                digest.update(oldBuf, 0, chunk)

                                oldPos += chunk
                                newPos += chunk
                                xRemaining -= chunk
                            }

                            if (newPos + y > newSize) {
                                throw PatchException("Corrupt patch: extra segment exceeds new size ($newPos + $y > $newSize)")
                            }

                            // 2. Read y bytes from extra block and copy directly to new file
                            var yRemaining = y
                            while (yRemaining > 0) {
                                val chunk = minOf(yRemaining, BUFFER_SIZE.toLong()).toInt()
                                readFully(extraStream, extraBuf, 0, chunk)
                                outStream.write(extraBuf, 0, chunk)
                                digest.update(extraBuf, 0, chunk)

                                newPos += chunk
                                yRemaining -= chunk
                            }

                            // 3. Adjust old position
                            oldPos += z
                            onProgress?.invoke(newPos, newSize)
                        }

                        if (newPos != newSize) {
                            throw PatchException("Reconstructed file size mismatch: expected $newSize, actual $newPos")
                        }
                    }
                } finally {
                    runCatching { ctrlStream.close() }
                    runCatching { diffStream.close() }
                    runCatching { extraStream.close() }
                }
            }

            val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
            if (expectedTargetSha256 != null && !expectedTargetSha256.equals(actualSha256, ignoreCase = true)) {
                tempTarget.delete()
                throw ChecksumMismatchException(expectedTargetSha256.lowercase(Locale.US), actualSha256)
            }

            // Atomic rename to final target
            if (targetApkFile.exists()) {
                targetApkFile.delete()
            }
            if (!tempTarget.renameTo(targetApkFile)) {
                // Fallback copy if rename across mount fails
                tempTarget.inputStream().use { input ->
                    targetApkFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                tempTarget.delete()
            }

            return actualSha256
        } catch (e: Exception) {
            tempTarget.delete()
            if (e is PatchException || e is ChecksumMismatchException) throw e
            throw PatchException("Failed to apply patch: ${e.message}", e)
        }
    }

    /**
     * Reads a 64-bit integer encoded with bsdiff's sign-magnitude little-endian representation.
     */
    fun readOffT(buf: ByteArray, offset: Int): Long {
        var y = buf[offset + 7].toLong() and 0x7FL
        for (i in 6 downTo 0) {
            y = (y shl 8) or (buf[offset + i].toLong() and 0xFFL)
        }
        if ((buf[offset + 7].toInt() and 0x80) != 0) {
            y = -y
        }
        return y
    }

    private fun readFully(stream: InputStream, buf: ByteArray, offset: Int, length: Int) {
        var n = 0
        while (n < length) {
            val count = stream.read(buf, offset + n, length - n)
            if (count < 0) {
                throw EOFException("Unexpected end of stream: read $n bytes, expected $length")
            }
            n += count
        }
    }

    private fun readFully(raf: RandomAccessFile, buf: ByteArray, offset: Int, length: Int) {
        var n = 0
        while (n < length) {
            val count = raf.read(buf, offset + n, length - n)
            if (count < 0) {
                throw EOFException("Unexpected end of file in base APK: read $n bytes, expected $length")
            }
            n += count
        }
    }

    private fun InputStream.skipFully(bytes: Long) {
        var remaining = bytes
        while (remaining > 0) {
            val skipped = skip(remaining)
            if (skipped <= 0) {
                // If skip() returns 0, try reading 1 byte to ensure progress
                if (read() == -1) throw EOFException("Unable to skip $bytes bytes in stream")
                remaining -= 1
            } else {
                remaining -= skipped
            }
        }
    }

    /**
     * Helper stream to restrict reading past a specified byte count without closing parent.
     */
    private class BoundedInputStream(
        private val input: InputStream,
        private var remaining: Long,
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = input.read()
            if (b != -1) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val read = input.read(b, off, toRead)
            if (read > 0) remaining -= read
            return read
        }

        override fun close() {
            // Do not close underlying file input stream
        }
    }
}
