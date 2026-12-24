package app.gaku.dictionary

import app.gaku.dictionary.sudachi.SudachiNative
import app.gaku.dictionary.sudachi.SudachiTokenizer
import app.gaku.model.WordStatus
import io.gaku.nativebridge.GakuNative
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Verifies that Sudachi.rs loads the bundled zero-copy `GSD1` compact dictionary (`system_compact.gsd`)
 * out of the box as Gaku's default offline tokenizer, and integrates cleanly with [Dictionary] / [SudachiParser].
 */
class SudachiGsd1Test {

    private fun resolveAsset(relPath: String): File {
        val candidates = listOf(
            File("src/main/assets/$relPath"),
            File("core/dictionary/src/main/assets/$relPath"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Asset not found: $relPath (cwd=${File(".").absolutePath})")
    }

    @Test
    fun bundledCompactGsd1LoadsAndTokenizesOutOfTheBox() {
        assumeTrue("Host libgaku_sudachi.so not loaded: ${SudachiNative.loadError}", SudachiNative.loadError == null)
        val gsdFile = resolveAsset("sudachi/system_compact.gsd")
        assertTrue("Bundled system_compact.gsd must exist", gsdFile.isFile)
        assertTrue("Bundled system_compact.gsd must be compact (< 20 MiB)", gsdFile.length() < 20L * 1024 * 1024)

        val tok = SudachiTokenizer.openFile(gsdFile)
        try {
            assertTrue("SudachiTokenizer.isInstalled should be true for bundled GSD1", tok.isInstalled)
            assertTrue("warmUp() should succeed on GSD1", tok.warmUp())
            assertTrue("isLoaded should be true", tok.isLoaded)

            // 1. Complex inflection chain + Jiten merge
            val t1 = tok.tokenize("食べさせられなかった", mode = 'B', merged = true)
            assertNotNull(t1)
            assertEquals(1, t1!!.size)
            assertEquals("食べさせられなかった", t1[0].surface)
            assertEquals("食べる", t1[0].lemma)
            assertEquals("infl", t1[0].merge)

            // 2. Proper nouns + common names + verb chain
            val t2 = tok.tokenize("田中さんと山田太郎は東京に住んでいる", mode = 'B', merged = true)
            assertNotNull(t2)
            assertEquals(
                listOf("田中", "さん", "と", "山田", "太郎", "は", "東京", "に", "住んでいる"),
                t2!!.map { it.surface },
            )
            assertEquals("住む", t2.last().lemma)

            // 3. JoinNumericPlugin + reading/normalized
            val t3 = tok.tokenize("人口は5億8000万人です", mode = 'B', merged = true)
            assertNotNull(t3)
            assertEquals(listOf("人口", "は", "5億8000万", "人", "です"), t3!!.map { it.surface })

            // 4. Mode A vs Mode C split units
            val mA = tok.tokenize("図書館で日本語の本を借りました", mode = 'A', merged = false)
            val mC = tok.tokenize("図書館で日本語の本を借りました", mode = 'C', merged = false)
            assertNotNull(mA)
            assertNotNull(mC)
            assertTrue("Mode A should split finer than or equal to Mode C", mA!!.size >= mC!!.size)
        } finally {
            tok.close()
        }
    }

    @Test
    fun dictionaryDefaultsToSudachiWithBundledGsd1AndSupportsBuiltinFallback() {
        assumeTrue("Host libgaku_sudachi.so not loaded: ${SudachiNative.loadError}", SudachiNative.loadError == null)
        assumeTrue("Host libgaku_native.so not loaded", GakuNative.isLoaded)

        val gsdFile = resolveAsset("sudachi/system_compact.gsd")
        val gdictFile = resolveAsset("dict/gaku.gdict")
        val deinflectFile = resolveAsset("dict/deinflect.dat")

        val tok = SudachiTokenizer.openFile(gsdFile)
        val deinf = deinflectFile.bufferedReader(Charsets.UTF_8).use { Deinflector(it) }
        val dict = Dictionary.openFile(gdictFile, deinf)
        try {
            dict.sudachi = tok
            // Default preferSudachi is { true } -> SudachiParser runs automatically!
            assertTrue(dict.preferSudachi())
            val parsed = dict.parse("図書館で日本語の本を借りました", { _, _ -> WordStatus.UNKNOWN })
            assertEquals(SudachiParser.BACKEND, parsed.backend)
            assertTrue("Expected compound join 図書館", parsed.words.any { it.surface == "図書館" })
            assertTrue("Expected lemmatized 借りました -> 借りる", parsed.words.any { it.surface == "借りました" && it.lemma == "借りる" })

            // Disabling preferSudachi falls back cleanly to built-in DP parser
            dict.preferSudachi = { false }
            val fallback = dict.parse("本を読んでいます", { _, _ -> WordStatus.UNKNOWN })
            assertEquals("Offline (JMdict)", fallback.backend)
            assertFalse(fallback.words.isEmpty())
        } finally {
            tok.close()
            dict.close()
        }
    }
}
