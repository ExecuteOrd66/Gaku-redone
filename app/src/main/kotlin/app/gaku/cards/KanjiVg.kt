package app.gaku.cards

import android.content.Context
import android.graphics.Path
import android.util.Log
import android.util.LruCache
import app.gaku.dictionary.AssetStamp
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Inflater

/**
 * KanjiVG stroke-order data (© Ulrich Apel and contributors, CC BY-SA 3.0, https://kanjivg.tagaini.net).
 * The bundled asset is built by tools/build_kanjivg.py. It is extracted once per APK build to app storage (assets are
 * compressed, so no openFd) and read by random access; parsed glyphs are cached. Call [get] off the main thread.
 */
object KanjiVg {
    class Stroke(val d: String, val path: Path, val numX: Float, val numY: Float, val startX: Float, val startY: Float)
    class Glyph(val codepoint: Int, val strokes: List<Stroke>)

    const val SIZE = 109f // KanjiVG viewBox
    private const val ASSET = "kanjivg/kanjivg.bin"
    private const val TAG = "KanjiVg"

    private var file: RandomAccessFile? = null
    private var index: ByteBuffer? = null
    private var count = 0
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
        if (file != null) return
        val dir = File(ctx.noBackupFilesDir, "kanjivg").apply { mkdirs() }
        val bin = File(dir, "kanjivg.bin"); val stamp = File(dir, "stamp")
        val want = AssetStamp.of(ctx)
        if (!bin.exists() || !stamp.exists() || stamp.readText() != want) {
            val tmp = File(dir, "kanjivg.tmp")
            ctx.assets.open(ASSET).use { i -> tmp.outputStream().use { o -> i.copyTo(o, 64 * 1024) } }
            if (!tmp.renameTo(bin)) { bin.delete(); tmp.renameTo(bin) }
            stamp.writeText(want)
        }
        val raf = RandomAccessFile(bin, "r")
        val head = ByteArray(8); raf.readFully(head)
        require(String(head, 0, 4) == "KVG1") { "bad kanjivg asset" }
        count = ByteBuffer.wrap(head, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
        val idx = ByteArray(count * 12); raf.readFully(idx)
        index = ByteBuffer.wrap(idx).order(ByteOrder.LITTLE_ENDIAN)
        file = raf
    }

    private fun load(ctx: Context, cp: Int): Glyph? {
        open(ctx)
        val idx = index!!
        var lo = 0; var hi = count - 1; var at = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val v = idx.getInt(mid * 12)
            if (v < cp) lo = mid + 1 else if (v > cp) hi = mid - 1 else { at = mid; break }
        }
        if (at < 0) return null
        val off = idx.getInt(at * 12 + 4).toLong(); val len = idx.getInt(at * 12 + 8)
        val raw = ByteArray(len)
        file!!.apply { seek(off); readFully(raw) }
        val inf = Inflater(true)
        val out = java.io.ByteArrayOutputStream(len * 4)
        try {
            inf.setInput(raw); val buf = ByteArray(4096)
            while (!inf.finished()) { val n = inf.inflate(buf); if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break; out.write(buf, 0, n) }
        } finally { inf.end() }
        val strokes = out.toString("UTF-8").split('\n').mapNotNull { ln ->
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
