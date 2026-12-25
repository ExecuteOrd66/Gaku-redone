package app.gaku.updater

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

class BspatchEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun testReadOffTEncoding() {
        val buf = ByteArray(24)

        // 0
        assertEquals(0L, BspatchEngine.readOffT(buf, 0))

        // 42
        buf[0] = 42
        assertEquals(42L, BspatchEngine.readOffT(buf, 0))

        // -42 (sign bit on byte 7)
        buf[7] = 0x80.toByte()
        assertEquals(-42L, BspatchEngine.readOffT(buf, 0))

        // 65536 (0x00010000)
        val buf2 = ByteArray(8)
        buf2[2] = 1
        assertEquals(65536L, BspatchEngine.readOffT(buf2, 0))

        // -65536
        buf2[7] = 0x80.toByte()
        assertEquals(-65536L, BspatchEngine.readOffT(buf2, 0))
    }

    @Test
    fun testPatchApplicationWithSystemBsdiff() {
        val oldFile = tempFolder.newFile("base.apk")
        val newFile = tempFolder.newFile("target.apk")
        val patchFile = tempFolder.newFile("delta.patch")
        val reconstructedFile = tempFolder.newFile("reconstructed.apk")

        // Construct synthetic APK-like data with common repeating and modified blocks
        val baseData = buildString {
            append("PK\u0003\u0004") // ZIP header
            repeat(500) { append("BaseClassesData_ABC_123_CommonFramework_") }
            repeat(200) { append("OldResourceSection_Japanese_English_JMdict_") }
        }.toByteArray(Charsets.UTF_8)

        val targetData = buildString {
            append("PK\u0003\u0004") // ZIP header
            repeat(500) { append("BaseClassesData_ABC_123_CommonFramework_") }
            repeat(200) { append("NewResourceSection_Japanese_English_GDK2Sudachi_") }
            repeat(50) { append("BrandNewExtraFeatureClasses_DeltaUpdate_") }
        }.toByteArray(Charsets.UTF_8)

        oldFile.writeBytes(baseData)
        newFile.writeBytes(targetData)

        // Generate patch using bsdiff CLI
        val process = ProcessBuilder("bsdiff", oldFile.absolutePath, newFile.absolutePath, patchFile.absolutePath)
            .redirectErrorStream(true)
            .start()
        val exitCode = process.waitFor()
        assertEquals("bsdiff should succeed", 0, exitCode)
        assertTrue("Patch file should be created", patchFile.length() > 32)

        // Compute expected SHA-256
        val targetSha256 = MessageDigest.getInstance("SHA-256").digest(targetData)
            .joinToString("") { "%02x".format(it) }

        var progressReported = false
        val computedSha256 = BspatchEngine.patch(
            baseApkFile = oldFile,
            patchFile = patchFile,
            targetApkFile = reconstructedFile,
            expectedTargetSha256 = targetSha256,
            onProgress = { written, total ->
                assertTrue(written <= total)
                progressReported = true
            }
        )

        assertEquals("SHA-256 should match", targetSha256, computedSha256)
        assertArrayEquals("Reconstructed file content must match target byte-for-byte", targetData, reconstructedFile.readBytes())
        assertTrue("Progress should have been reported", progressReported)
    }

    @Test
    fun testChecksumMismatchThrowsException() {
        val oldFile = tempFolder.newFile("base2.apk")
        val newFile = tempFolder.newFile("target2.apk")
        val patchFile = tempFolder.newFile("delta2.patch")
        val reconstructedFile = tempFolder.newFile("reconstructed2.apk")

        oldFile.writeText("Old file content 12345")
        newFile.writeText("New file content 67890")

        ProcessBuilder("bsdiff", oldFile.absolutePath, newFile.absolutePath, patchFile.absolutePath).start().waitFor()

        assertThrows(ChecksumMismatchException::class.java) {
            BspatchEngine.patch(
                baseApkFile = oldFile,
                patchFile = patchFile,
                targetApkFile = reconstructedFile,
                expectedTargetSha256 = "0000000000000000000000000000000000000000000000000000000000000000",
            )
        }
    }

    @Test
    fun testInvalidHeaderThrowsPatchException() {
        val oldFile = tempFolder.newFile("base3.apk")
        val badPatchFile = tempFolder.newFile("bad.patch")
        val targetFile = tempFolder.newFile("target3.apk")

        oldFile.writeText("Old")
        badPatchFile.writeText("NOT_BSDIFF40_HEADER_SOME_GARBAGE_DATA")

        assertThrows(PatchException::class.java) {
            BspatchEngine.patch(
                baseApkFile = oldFile,
                patchFile = badPatchFile,
                targetApkFile = targetFile,
            )
        }
    }
}
