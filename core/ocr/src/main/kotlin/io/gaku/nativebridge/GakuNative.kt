package io.gaku.nativebridge

import java.nio.ByteBuffer

/**
 * JNI bridge to `libgaku_native.so` (`native/gaku-native/src/jni_bridge.cpp`).
 *
 * Loading is guarded so pure JVM unit tests and environments without the native shared library
 * fall back cleanly to Kotlin implementations without throwing [UnsatisfiedLinkError].
 */
object GakuNative {

    @Volatile
    private var loadAttempted = false

    @Volatile
    private var loaded = false

    /** True once `libgaku_native.so` has been successfully loaded into the current process. */
    val isLoaded: Boolean
        get() {
            if (!loadAttempted) {
                synchronized(this) {
                    if (!loadAttempted) {
                        loaded = try {
                            System.loadLibrary("gaku_native")
                            true
                        } catch (_: Throwable) {
                            false
                        }
                        loadAttempted = true
                    }
                }
            }
            return loaded
        }

    // ----------------------------------------------------------------------------------------- Frame Diff / Auto-Rescan

    @JvmStatic
    external fun nativeCreateRescanState(staticMs: Int, cooldownMs: Int, deadband: Int): Long

    @JvmStatic
    external fun nativeDestroyRescanState(handle: Long)

    @JvmStatic
    external fun nativeConfigureRescan(handle: Long, staticMs: Int, cooldownMs: Int, deadband: Int)

    @JvmStatic
    external fun nativeSetRescanPaused(handle: Long, paused: Boolean)

    @JvmStatic
    external fun nativeResetRescan(handle: Long)

    @JvmStatic
    external fun nativeNotifyOcrComplete(handle: Long, timestampNs: Long)

    @JvmStatic
    external fun nativeUpdateRescanBaseline(
        handle: Long,
        rgbaBuf: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        imgW: Int,
        imgH: Int,
        roiX: Int,
        roiY: Int,
        roiW: Int,
        roiH: Int,
        timestampNs: Long,
    )

    @JvmStatic
    external fun nativeProcessRescanFrame(
        handle: Long,
        rgbaBuf: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        imgW: Int,
        imgH: Int,
        roiX: Int,
        roiY: Int,
        roiW: Int,
        roiH: Int,
        timestampNs: Long,
        outMetrics: FloatArray?,
    ): Int

    // ----------------------------------------------------------------------------------------- OCR Preprocessors

    @JvmStatic
    external fun nativeDetPreprocessRgba(
        rgbaBuf: ByteBuffer,
        srcStride: Int,
        srcX: Int,
        srcY: Int,
        srcW: Int,
        srcH: Int,
        dstFloatBuf: ByteBuffer,
        dstW: Int,
        dstH: Int,
        dstValidW: Int,
        dstValidH: Int,
        nchw: Boolean,
    )

    @JvmStatic
    external fun nativeDetPreprocessRgbaToArray(
        rgbaBuf: ByteBuffer,
        srcStride: Int,
        srcX: Int,
        srcY: Int,
        srcW: Int,
        srcH: Int,
        dstArr: FloatArray,
        dstW: Int,
        dstH: Int,
        dstValidW: Int,
        dstValidH: Int,
        nchw: Boolean,
    )

    @JvmStatic
    external fun nativeRecPreprocessRgba(
        rgbaBuf: ByteBuffer,
        srcStride: Int,
        srcX: Int,
        srcY: Int,
        srcW: Int,
        srcH: Int,
        dstFloatBuf: ByteBuffer,
        recW: Int,
        recH: Int,
        dstValidW: Int,
        nchw: Boolean,
    )

    @JvmStatic
    external fun nativeRecPreprocessRgbaToArray(
        rgbaBuf: ByteBuffer,
        srcStride: Int,
        srcX: Int,
        srcY: Int,
        srcW: Int,
        srcH: Int,
        dstArr: FloatArray,
        recW: Int,
        recH: Int,
        dstValidW: Int,
        nchw: Boolean,
    )

    // ----------------------------------------------------------------------------------------- OCR Postprocessors

    @JvmStatic
    external fun nativeCtcDecode(
        probsArr: FloatArray,
        T: Int,
        K: Int,
        topK: Int,
        minProb: Float,
        stepWidth: Float,
        outSpanMeta: IntArray,
        outSpanFloat: FloatArray,
        outCandIdx: IntArray,
        outCandProb: FloatArray,
    ): Int

    @JvmStatic
    external fun nativeDbPostProcess(
        probArr: FloatArray,
        d: Int,
        nw: Int,
        nh: Int,
        detThresh: Float,
        boxThresh: Float,
        unclipRatio: Float,
        scale: Float,
        origW: Int,
        origH: Int,
        outBoxes: IntArray,
    ): Int

    // ----------------------------------------------------------------------------------------- .gdict Dictionary Engine

    @JvmStatic
    external fun nativeGDictOpenFd(fd: Int, offset: Long, length: Long): Long

    @JvmStatic
    external fun nativeGDictOpenPath(path: String): Long

    @JvmStatic
    external fun nativeGDictClose(handle: Long)

    @JvmStatic
    external fun nativeGDictStats(handle: Long, outStats: LongArray): Boolean

    @JvmStatic
    external fun nativeGDictLookupExact(handle: Long, key: String): IntArray

    @JvmStatic
    external fun nativeGDictLookupPrefixes(handle: Long, text: String, maxBytes: Int): IntArray

    @JvmStatic
    external fun nativeGDictGetMeta(handle: Long, entryId: Int): Long

    @JvmStatic
    external fun nativeGDictGetMetaBatch(handle: Long, entryIds: IntArray, outMeta: LongArray): Int

    @JvmStatic
    external fun nativeGDictGetEntryPayload(handle: Long, entryId: Int): ByteArray?

    @JvmStatic
    external fun nativeGDictGetKanjiPayload(handle: Long, codepoint: Int): ByteArray?

    @JvmStatic
    external fun nativeGDictGetMultiPitch(handle: Long, entryId: Int): ByteArray?

    @JvmStatic
    external fun nativeGDictGetFlags(handle: Long): Int

    // --- GDK2 Extended Reader Endpoints ---

    @JvmStatic
    external fun nativeGDictGetFormatVersion(handle: Long): Int

    @JvmStatic
    external fun nativeGDictGetSchemaJson(handle: Long): String?

    @JvmStatic
    external fun nativeGDictGetEntryJson(handle: Long, entryId: Int): String?

    @JvmStatic
    external fun nativeGDictLookupTermMeta(handle: Long, key: String): String?

    // ----------------------------------------------------------------------------------------- .gdict Streaming Builder (Legacy GDK1)

    @JvmStatic
    external fun nativeGDictBuilderCreate(flags: Int, zstdLevel: Int, trainDict: Boolean): Long

    @JvmStatic
    external fun nativeGDictBuilderAddEntry(
        builderHandle: Long,
        keys: Array<String>,
        freqRank: Int,
        posMask: Int,
        common: Boolean,
        kanaOnly: Boolean,
        jlpt: Int,
        pitchDownstep: Int,
        hasRestr: Boolean,
        payload: ByteArray,
    ): Int

    @JvmStatic
    external fun nativeGDictBuilderAddKanji(builderHandle: Long, codepoint: Int, payload: ByteArray): Boolean

    @JvmStatic
    external fun nativeGDictBuilderAddMultiPitch(builderHandle: Long, entryId: Int, downsteps: ByteArray): Boolean

    @JvmStatic
    external fun nativeGDictBuilderFinish(builderHandle: Long, outputPath: String): Boolean

    @JvmStatic
    external fun nativeGDictBuilderDestroy(builderHandle: Long)

    // ----------------------------------------------------------------------------------------- Unified GDK2 Streaming Builder

    @JvmStatic
    external fun nativeGDict2BuilderCreate(
        kind: Int,
        title: String,
        revision: String,
        monolingual: Boolean,
        zstdLevel: Int,
        compressedKeys: Boolean,
    ): Long

    @JvmStatic
    external fun nativeGDict2BuilderAddYomitanEntry(
        builderHandle: Long,
        headword: String,
        reading: String,
        defTags: String,
        rules: String,
        score: Int,
        sequence: Int,
        termTags: String,
        definitionsJson: String,
    ): Int

    @JvmStatic
    external fun nativeGDict2BuilderAddTermMeta(
        builderHandle: Long,
        term: String,
        mode: String,
        dataJson: String,
    ): Boolean

    @JvmStatic
    external fun nativeGDict2BuilderAddKanji(
        builderHandle: Long,
        codepoint: Int,
        payload: ByteArray,
    ): Boolean

    @JvmStatic
    external fun nativeGDict2BuilderFinish(builderHandle: Long, outputPath: String): Boolean

    @JvmStatic
    external fun nativeGDict2BuilderDestroy(builderHandle: Long)

    @JvmStatic
    external fun nativeJpLexEncode(text: String): ByteArray

    @JvmStatic
    external fun nativeJpLexDecode(jplex: ByteArray): String

    // ----------------------------------------------------------------------------------------- Zstd Decompression

    @JvmStatic
    external fun nativeZstdDecompress(src: ByteArray, dict: ByteArray?, maxOutLen: Int): ByteArray?

    // ----------------------------------------------------------------------------------------- Hardware Capability Probe

    @JvmStatic
    external fun nativeProbeHardware(): String

    fun probeHardwareJsonOrNull(): String? {
        if (!isLoaded) return null
        return runCatching { nativeProbeHardware() }.getOrNull()
    }
}
