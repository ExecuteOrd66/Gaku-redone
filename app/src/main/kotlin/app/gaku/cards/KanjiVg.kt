package app.gaku.cards

import android.content.Context
import android.graphics.Path
import android.util.Log
import android.util.LruCache
import io.gaku.nativebridge.GakuNative
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.zip.Inflater

/**
 * KanjiVG stroke-order data (© Ulrich Apel and contributors, CC BY-SA 3.0, https://kanjivg.tagaini.net).
 *
 * The bundled uncompressed asset (`assets/kanjivg/kanjivg.bin`, built by `tools/build_kanjivg.py`) is
 * zero-copy `mmap`-ed directly from the APK via [android.content.res.AssetManager.openFd] (0 bytes
 * extracted to app storage). Supports both:
 * - **KVG2**: Zstd-19 compressed 16 KB frames with a trained SVG-path dictionary, decompressed via
 *   [GakuNative.nativeZstdDecompress] and cached in a 16-slot LRU frame cache (with a host JVM
 *   `zstd` fallback when native libraries are unavailable in unit tests).
 * - **KVG1**: legacy per-glyph raw-DEFLATE format.
 *
 * Parsed glyphs are cached in memory; call [get] off the main thread.
 */
object KanjiVg {
    class Stroke(val d: String, val path: Path, val numX: Float, val numY: Float, val startX: Float, val startY: Float)
    class Glyph(val codepoint: Int, val strokes: List<Stroke>)

    const val SIZE = 109f // KanjiVG viewBox
    private const val ASSET = "kanjivg/kanjivg.bin"
    private const val TAG = "KanjiVg"

    private const val FORMAT_NONE = 0
    private const val FORMAT_KVG1 = 1
    private const val FORMAT_KVG2 = 2

    private const val KVG2_HEADER_SIZE = 32
    private const val KVG2_GLYPH_STRIDE = 12
    private const val KVG2_FRAME_STRIDE = 12
    private const val KVG1_GLYPH_STRIDE = 12

    private var dataBuf: ByteBuffer? = null
    private var format = FORMAT_NONE
    private var count = 0

    // KVG2 header offsets & dictionary
    private var frameCount = 0
    private var indexOff = 0
    private var frameDirOff = 0
    private var poolOff = 0
    private var dictBytes: ByteArray? = null
    @Volatile
    private var hostDictTmpFile: File? = null

    private val frameCache = LruCache<Int, ByteArray>(16)
    private val cache = LruCache<Int, Glyph>(64)
    private val missing = HashSet<Int>()

    /** Cached glyph, or null if not loaded yet (never touches disk). */
    fun peek(cp: Int): Glyph? = cache.get(cp)

    @Synchronized
    fun get(ctx: Context, cp: Int): Glyph? {
        cache.get(cp)?.let { return it }
        if (cp in missing) return null
        return runCatching { load(ctx, cp) }.onFailure { Log.w(TAG, "load $cp", it) }.getOrNull()
            ?.also { cache.put(cp, it) } ?: run { missing.add(cp); null }
    }

    private fun open(ctx: Context) {
        if (dataBuf != null) return
        // Reclaim legacy 3.4 MiB extracted kanjivg directory from older installs
        runCatching {
            val legacyDir = File(ctx.noBackupFilesDir, "kanjivg")
            if (legacyDir.isDirectory) legacyDir.deleteRecursively()
        }
        val buf = mapAssetZeroCopy(ctx) ?: readAssetInMemory(ctx)
        initFromBuffer(buf)
    }

    private fun mapAssetZeroCopy(ctx: Context): ByteBuffer? = runCatching {
        ctx.assets.openFd(ASSET).use { afd ->
            FileInputStream(afd.fileDescriptor).use { fis ->
                fis.channel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.length)
                    .order(ByteOrder.LITTLE_ENDIAN)
            }
        }
    }.getOrNull()

    private fun readAssetInMemory(ctx: Context): ByteBuffer {
        val bytes = ctx.assets.open(ASSET).use { it.readBytes() }
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    }

    private fun initFromBuffer(buf: ByteBuffer) {
        require(buf.capacity() >= 8) { "kanjivg asset too small: ${buf.capacity()}" }
        val le = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val m0 = le.get(0).toInt().toChar()
        val m1 = le.get(1).toInt().toChar()
        val m2 = le.get(2).toInt().toChar()
        val m3 = le.get(3).toInt().toChar()
        val magic = charArrayOf(m0, m1, m2, m3).concatToString()
        when (magic) {
            "KVG2" -> {
                require(le.capacity() >= KVG2_HEADER_SIZE) { "truncated KVG2 header" }
                count = le.getInt(4)
                frameCount = le.getInt(8)
                val dictOff = le.getInt(12)
                val dictLen = le.getInt(16)
                indexOff = le.getInt(20)
                frameDirOff = le.getInt(24)
                poolOff = le.getInt(28)
                dictBytes = if (dictLen > 0) readSlice(le, dictOff, dictLen) else null
                format = FORMAT_KVG2
                dataBuf = le
            }
            "KVG1" -> {
                count = le.getInt(4)
                indexOff = 8
                format = FORMAT_KVG1
                dataBuf = le
            }
            else -> throw IllegalArgumentException("bad kanjivg asset magic: $magic")
        }
    }

    private fun readSlice(buf: ByteBuffer, offset: Int, length: Int): ByteArray {
        val out = ByteArray(length)
        val dup = buf.duplicate()
        dup.position(offset)
        dup.get(out, 0, length)
        return out
    }

    private fun load(ctx: Context, cp: Int): Glyph? {
        open(ctx)
        val text = when (format) {
            FORMAT_KVG2 -> loadKvg2Text(cp)
            FORMAT_KVG1 -> loadKvg1Text(cp)
            else -> null
        } ?: return null
        return parseGlyph(cp, text)
    }

    private fun loadKvg2Text(cp: Int): String? {
        val buf = dataBuf ?: return null
        var lo = 0
        var hi = count - 1
        var at = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val v = buf.getInt(indexOff + mid * KVG2_GLYPH_STRIDE)
            if (v < cp) lo = mid + 1 else if (v > cp) hi = mid - 1 else { at = mid; break }
        }
        if (at < 0) return null
        val base = indexOff + at * KVG2_GLYPH_STRIDE
        val frameId = buf.getShort(base + 4).toInt() and 0xFFFF
        val inFrameOff = buf.getShort(base + 6).toInt() and 0xFFFF
        val rawLen = buf.getShort(base + 8).toInt() and 0xFFFF
        if (frameId >= frameCount) return null

        val frame = getOrDecodeKvg2Frame(buf, frameId) ?: return null
        if (inFrameOff + rawLen > frame.size) return null
        return String(frame, inFrameOff, rawLen, Charsets.UTF_8)
    }

    private fun getOrDecodeKvg2Frame(buf: ByteBuffer, frameId: Int): ByteArray? {
        frameCache.get(frameId)?.let { return it }
        val fBase = frameDirOff + frameId * KVG2_FRAME_STRIDE
        val compOff = buf.getInt(fBase)
        val compLen = buf.getInt(fBase + 4)
        val rawLen = buf.getInt(fBase + 8)
        val comp = readSlice(buf, poolOff + compOff, compLen)
        val decoded = decompressZstd(comp, dictBytes, rawLen) ?: return null
        frameCache.put(frameId, decoded)
        return decoded
    }

    private fun decompressZstd(comp: ByteArray, dict: ByteArray?, rawLen: Int): ByteArray? {
        if (GakuNative.isLoaded) {
            GakuNative.nativeZstdDecompress(comp, dict, rawLen)?.let { return it }
        }
        return decompressZstdJvmFallback(comp, dict)
    }

    /**
     * Pure-JVM / host unit-test fallback (e.g. Robolectric) when `libgaku_native.so` is not loaded.
     * Never reached on Android devices where `libgaku_native.so` is always bundled.
     */
    private fun decompressZstdJvmFallback(comp: ByteArray, dict: ByteArray?): ByteArray? = runCatching {
        val cmd = ArrayList<String>(6).apply {
            add("zstd")
            add("-d")
            add("--stdout")
            add("-q")
            if (dict != null && dict.isNotEmpty()) {
                val df = hostDictTmpFile?.takeIf { it.isFile } ?: File.createTempFile("kvg2_", ".dict").also {
                    it.deleteOnExit()
                    it.writeBytes(dict)
                    hostDictTmpFile = it
                }
                add("-D")
                add(df.absolutePath)
            }
        }
        val proc = ProcessBuilder(cmd).start()
        proc.outputStream.use { it.write(comp) }
        val out = proc.inputStream.use { it.readBytes() }
        val code = proc.waitFor()
        if (code == 0) out else null
    }.getOrNull()

    private fun loadKvg1Text(cp: Int): String? {
        val buf = dataBuf ?: return null
        var lo = 0
        var hi = count - 1
        var at = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val v = buf.getInt(indexOff + mid * KVG1_GLYPH_STRIDE)
            if (v < cp) lo = mid + 1 else if (v > cp) hi = mid - 1 else { at = mid; break }
        }
        if (at < 0) return null
        val base = indexOff + at * KVG1_GLYPH_STRIDE
        val off = buf.getInt(base + 4)
        val len = buf.getInt(base + 8)
        val raw = readSlice(buf, off, len)
        val inf = Inflater(true)
        val out = ByteArrayOutputStream(len * 4)
        try {
            inf.setInput(raw)
            val tmp = ByteArray(4096)
            while (!inf.finished()) {
                val n = inf.inflate(tmp)
                if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
                out.write(tmp, 0, n)
            }
        } finally {
            inf.end()
        }
        return out.toString("UTF-8")
    }

    private fun parseGlyph(cp: Int, text: String): Glyph {
        val strokes = text.split('\n').mapNotNull { ln ->
            val bar = ln.indexOf('|'); if (bar < 0) return@mapNotNull null
            val (nx, ny) = ln.substring(0, bar).split(',').map { it.toFloat() }
            val d = ln.substring(bar + 1)
            val p = SvgPath.parse(d)
            Stroke(d, p.path, nx, ny, p.startX, p.startY)
        }
        return Glyph(cp, strokes)
    }
}

/** Minimal SVG path-data parser (M L H V C S Q T Z, absolute and relative) → [android.graphics.Path]. */
object SvgPath {
    class Result(val path: Path, val startX: Float, val startY: Float)

    fun parse(d: String): Result {
        val p = Path()
        var i = 0; val n = d.length
        var cmd = 'M'
        var x = 0f; var y = 0f; var sx = 0f; var sy = 0f
        var cx = 0f; var cy = 0f // last control point
        var prev = ' '
        var startX = Float.NaN; var startY = 0f

        fun skip() { while (i < n && (d[i] == ' ' || d[i] == ',' || d[i] == '\n' || d[i] == '\t')) i++ }
        fun num(): Float {
            skip()
            val st = i
            if (i < n && (d[i] == '-' || d[i] == '+')) i++
            var dot = false
            while (i < n) {
                val c = d[i]
                if (c.isDigit()) i++
                else if (c == '.' && !dot) { dot = true; i++ }
                else if ((c == 'e' || c == 'E') && i + 1 < n) { i++; if (d[i] == '-' || d[i] == '+') i++ }
                else break
            }
            return d.substring(st, i).toFloat()
        }
        fun hasNum(): Boolean { skip(); return i < n && (d[i].isDigit() || d[i] == '-' || d[i] == '+' || d[i] == '.') }

        while (true) {
            skip()
            if (i >= n) break
            if (d[i].isLetter()) { cmd = d[i]; i++ } else if (!hasNum()) { i++; continue }
            val rel = cmd.isLowerCase()
            val ox = if (rel) x else 0f; val oy = if (rel) y else 0f
            when (cmd.uppercaseChar()) {
                'M' -> {
                    x = ox + num(); y = oy + num(); p.moveTo(x, y); sx = x; sy = y
                    if (startX.isNaN()) { startX = x; startY = y }
                    cmd = if (rel) 'l' else 'L' // subsequent pairs are implicit lineto
                }
                'L' -> { x = ox + num(); y = oy + num(); p.lineTo(x, y) }
                'H' -> { x = ox + num(); p.lineTo(x, y) }
                'V' -> { y = (if (rel) y else 0f) + num(); p.lineTo(x, y) }
                'C' -> {
                    val x1 = ox + num(); val y1 = oy + num(); val x2 = ox + num(); val y2 = oy + num()
                    x = ox + num(); y = oy + num(); p.cubicTo(x1, y1, x2, y2, x, y); cx = x2; cy = y2
                }
                'S' -> {
                    val (x1, y1) = if (prev.uppercaseChar() in "CS") (2 * x - cx) to (2 * y - cy) else x to y
                    val x2 = ox + num(); val y2 = oy + num()
                    x = ox + num(); y = oy + num(); p.cubicTo(x1, y1, x2, y2, x, y); cx = x2; cy = y2
                }
                'Q' -> {
                    val x1 = ox + num(); val y1 = oy + num()
                    x = ox + num(); y = oy + num(); p.quadTo(x1, y1, x, y); cx = x1; cy = y1
                }
                'T' -> {
                    val (x1, y1) = if (prev.uppercaseChar() in "QT") (2 * x - cx) to (2 * y - cy) else x to y
                    x = ox + num(); y = oy + num(); p.quadTo(x1, y1, x, y); cx = x1; cy = y1
                }
                'Z' -> { p.close(); x = sx; y = sy }
                else -> { i++ }
            }
            prev = cmd
        }
        return Result(p, if (startX.isNaN()) 0f else startX, startY)
    }
}
