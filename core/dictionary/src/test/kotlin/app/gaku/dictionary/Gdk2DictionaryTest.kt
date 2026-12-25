package app.gaku.dictionary

import app.gaku.dictionary.imported.ImportedDictionaries
import app.gaku.dictionary.imported.StructuredContent
import app.gaku.model.ParsedText
import app.gaku.model.ParsedWord
import app.gaku.model.WordStatus
import com.google.gson.JsonParser
import io.gaku.nativebridge.GakuNative
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class Gdk2DictionaryTest {

    // ------------------------------------------------------------------------------------------ Pure Kotlin / Wire Format

    @Test
    fun entryMeta2BitLayoutMatchesSpec() {
        val freqRank = 42
        val posMask = Dictionary.POS_V1 or Dictionary.POS_N or Dictionary.POS_PN
        val common = true
        val jlpt = 5
        val blockId = 1023
        val inBlockIdx = 17
        val primaryPitch = 2
        val multiPitch = true
        val kanaOnly = false
        val hasRestr = true

        val word0 = (freqRank and 0xFFFF).toLong() or
            ((posMask and 0xFFF).toLong() shl 16) or
            ((if (common) 1L else 0L) shl 28) or
            ((jlpt and 0x7).toLong() shl 29)
        val word1 = (blockId and 0xFFFF).toLong() or
            ((inBlockIdx and 0xFF).toLong() shl 16) or
            ((primaryPitch and 0x1F).toLong() shl 24) or
            ((if (multiPitch) 1L else 0L) shl 29) or
            ((if (kanaOnly) 1L else 0L) shl 30) or
            ((if (hasRestr) 1L else 0L) shl 31)
        val packed = (word0 and 0xFFFFFFFFL) or (word1 shl 32)

        assertEquals(freqRank, Dictionary.metaFreqRank(packed))
        assertEquals(posMask, Dictionary.metaPosMask(packed))
        assertEquals(common, Dictionary.metaIsCommon(packed))
        assertEquals(jlpt, Dictionary.metaJlpt(packed))
        assertEquals(primaryPitch, Dictionary.metaPrimaryPitch(packed))
        assertEquals(multiPitch, Dictionary.metaMultiPitch(packed))
        assertEquals(kanaOnly, Dictionary.metaKanaOnly(packed))
        assertEquals(hasRestr, Dictionary.metaHasRestr(packed))
    }

    @Test
    fun posMaskMatchesDeinflectorEquivalence() {
        val cases = listOf(
            "v1" to Dictionary.POS_V1,
            "v1-s" to Dictionary.POS_V1,
            "v5k" to Dictionary.POS_V5,
            "v5r,vt" to Dictionary.POS_V5,
            "adj-i" to Dictionary.POS_ADJ_I,
            "adj-ix" to Dictionary.POS_ADJ_I,
            "vk" to Dictionary.POS_VK,
            "vs" to Dictionary.POS_VS,
            "vs-i,n" to (Dictionary.POS_VS or Dictionary.POS_N),
            "n,adv" to (Dictionary.POS_N or Dictionary.POS_ADV),
        )
        for ((csv, mask) in cases) {
            for (type in listOf(0xFF, 1, 2, 4, 8, 16, 1 or 2, 4 or 16)) {
                assertEquals(
                    "Mismatch for pos='$csv' type=$type",
                    Deinflector.posMatches(type, csv),
                    Dictionary.posMaskMatchesDeinflector(type, mask),
                )
            }
        }
    }

    @Test
    fun decodeKanjiPayloadParsesBinaryFormat() {
        val out = ByteArrayOutputStream()
        out.write(12) // strokes
        out.write(3)  // grade
        out.write(4)  // jlpt
        out.write(0x2A); out.write(0x01) // freq = 298 (little endian)
        fun writeList(items: List<String>) {
            out.write(items.size)
            for (s in items) {
                val b = s.toByteArray(Charsets.UTF_8)
                out.write(b.size)
                out.write(b)
            }
        }
        writeList(listOf("ショク", "ジキ"))
        writeList(listOf("た.べる", "く.う"))
        writeList(listOf("eat", "food"))

        val info = Dictionary.decodeKanjiPayload("食", out.toByteArray())
        assertNotNull(info)
        assertEquals("食", info!!.literal)
        assertEquals(12, info.strokes)
        assertEquals(3, info.grade)
        assertEquals(4, info.jlpt)
        assertEquals(298, info.freq)
        assertEquals(listOf("ショク", "ジキ"), info.onyomi)
        assertEquals(listOf("た.べる", "く.う"), info.kunyomi)
        assertEquals(listOf("eat", "food"), info.meanings)
    }

    @Test
    fun pitchCacheCachesHitsMissesAndClearsOnClose() {
        var lookupCalls = 0
        val dict = Dictionary.forPitchCacheTest { key, _, _ ->
            lookupCalls++
            when (key) {
                "食べる" -> listOf(2)
                "ねこ" -> listOf(1)
                "たべる" -> listOf(2)
                else -> emptyList()
            }
        }

        // 1. Repeated hit lookup invokes backend only once
        assertEquals(listOf(2), dict.pitch("食べる", "たべる"))
        assertEquals(1, lookupCalls)
        assertEquals(listOf(2), dict.pitch("食べる", "たべる"))
        assertEquals(listOf(2), dict.pitch("食べる", "たべる"))
        assertEquals("Cached pitch hit must not re-invoke backend", 1, lookupCalls)

        // 2. Kanji miss -> hiragana fallback hit caches resolved result
        assertEquals(listOf(1), dict.pitch("猫", "ねこ"))
        assertEquals(3, lookupCalls) // "猫" (miss) + "ねこ" (hit)
        assertEquals(listOf(1), dict.pitch("猫", "ねこ"))
        assertEquals("Cached fallback hit must not re-invoke backend", 3, lookupCalls)

        // 3. Negative (emptyList) miss is also cached so repeated misses skip backend
        assertEquals(emptyList<Int>(), dict.pitch("存在しない語", "そんざいしないご"))
        val afterFirstMiss = lookupCalls
        assertEquals(5, afterFirstMiss) // direct + hira fallback
        assertEquals(emptyList<Int>(), dict.pitch("存在しない語", "そんざいしないご"))
        assertEquals(emptyList<Int>(), dict.pitch("存在しない語", "そんざいしないご"))
        assertEquals("Cached emptyList() miss must not re-invoke backend", afterFirstMiss, lookupCalls)

        // 4. Blank reading shares cache entry with reading == expression
        assertEquals(listOf(2), dict.pitch("たべる", ""))
        assertEquals(afterFirstMiss + 1, lookupCalls)
        assertEquals(listOf(2), dict.pitch("たべる", "たべる"))
        assertEquals(afterFirstMiss + 1, lookupCalls)

        assertTrue("Expected populated pitchCache before close()", dict.pitchCacheSizeForTest() >= 4)

        // 5. close() clears pitchCache and prevents further lookups
        dict.close()
        assertEquals("close() must clear pitchCache", 0, dict.pitchCacheSizeForTest())
        assertEquals(emptyList<Int>(), dict.pitch("食べる", "たべる"))
        assertEquals(afterFirstMiss + 1, lookupCalls)
    }

    // ------------------------------------------------------------------------------------------ Native JNI: JP-Lex & Bundled GDK2

    @Test
    fun nativeJpLexRoundTripAndOrderPreservation() {
        assumeTrue("Host libgaku_native.so not loaded", GakuNative.isLoaded)
        val samples = listOf(
            "あ", "い", "たべる", "食べる", "ア", "カタカナ", "ラーメン",
            "日本", "図書館", "鬱", "𠀋", "CDプレーヤー",
        )
        for (s in samples) {
            val enc = GakuNative.nativeJpLexEncode(s)
            val dec = GakuNative.nativeJpLexDecode(enc)
            assertEquals("JP-Lex round-trip failed for $s", s, dec)
        }
        // Kana must compress 3x (1 byte/char vs 3 bytes/char UTF-8)
        val kana = "たべさせられなかった"
        val kanaEnc = GakuNative.nativeJpLexEncode(kana)
        assertEquals(kana.length, kanaEnc.size)

        // Verify strict Unicode lexicographical order preservation
        val sortedUtf8 = samples.sorted()
        val sortedJpLex = samples.sortedWith { a, b ->
            val ea = GakuNative.nativeJpLexEncode(a)
            val eb = GakuNative.nativeJpLexEncode(b)
            var cmp = 0
            val n = minOf(ea.size, eb.size)
            for (i in 0 until n) {
                val da = ea[i].toInt() and 0xFF
                val db = eb[i].toInt() and 0xFF
                if (da != db) { cmp = da - db; break }
            }
            if (cmp == 0) ea.size - eb.size else cmp
        }
        assertEquals(sortedUtf8, sortedJpLex)
    }

    @Test
    fun bundledGakuGdictLookupMetaPitchKanjiAndParse() {
        assumeTrue("Host libgaku_native.so not loaded", GakuNative.isLoaded)
        val dictAssetDir = findAssetDictDir()
        val gdictFile = File(dictAssetDir, "gaku.gdict")
        val deinflectFile = File(dictAssetDir, "deinflect.dat")
        assertTrue("Expected bundled gaku.gdict at ${gdictFile.absolutePath}", gdictFile.isFile)
        assertTrue("Expected deinflect.dat at ${deinflectFile.absolutePath}", deinflectFile.isFile)

        // Verify low-level GDK2 format version & schema JSON
        val rawHandle = GakuNative.nativeGDictOpenPath(gdictFile.absolutePath)
        assertTrue("Failed to open gaku.gdict", rawHandle != 0L)
        try {
            assertEquals(2, GakuNative.nativeGDictGetFormatVersion(rawHandle))
            val schemaJson = GakuNative.nativeGDictGetSchemaJson(rawHandle)
            assertNotNull(schemaJson)
            assertTrue(schemaJson!!.contains("JMDICT_BUNDLED"))
        } finally {
            GakuNative.nativeGDictClose(rawHandle)
        }

        val deinflector = Deinflector(deinflectFile.bufferedReader(Charsets.UTF_8))
        Dictionary.openFile(gdictFile, deinflector).use { dict ->
            assertTrue(dict.isNativeReady)

            // 1. Exact lookup + O(1) EntryMeta2 hot accessors
            val taberu = dict.matches("食べる")
            assertTrue("Expected matches for 食べる", taberu.isNotEmpty())
            val taberuId = taberu.first().entryIds.first()
            assertTrue("Expected common rank < 100 for 食べる", dict.freqRank(taberuId) < 100)
            assertTrue(dict.isCommon(taberuId))
            assertTrue((dict.posMaskOf(taberuId) and Dictionary.POS_V1) != 0)
            assertEquals(2, dict.primaryPitch(taberuId))

            val taberuEntry = dict.entry(taberuId)
            assertTrue("食べる" in taberuEntry.kanji)
            assertTrue("たべる" in taberuEntry.readings)
            assertTrue(taberuEntry.senses.any { s -> s.glosses.any { it.contains("eat", ignoreCase = true) } })

            // 2. Deinflected lookup (食べさせられなかった -> 食べる)
            val deinfMatches = dict.matches("食べさせられなかった")
            assertTrue(
                "Expected deinflected match 食べる for 食べさせられなかった",
                deinfMatches.any { it.term == "食べる" && it.reason.isNotEmpty() },
            )

            // 3. Kanjium pitch accent lookups (single, multi-reading, and cached hit/miss parity)
            assertEquals(listOf(2), dict.pitch("食べる", "たべる"))
            assertEquals(listOf(2), dict.pitch("食べる", "たべる"))
            assertEquals(emptyList<Int>(), dict.pitch("存在しないピッチ語", "そんざいしないぴっちご"))
            assertEquals(emptyList<Int>(), dict.pitch("存在しないピッチ語", "そんざいしないぴっちご"))
            val nihonPitch = dict.pitch("日本", "にほん")
            val nipponPitch = dict.pitch("日本", "にっぽん")
            assertTrue("Expected pitch for 日本(にほん)", nihonPitch.isNotEmpty())
            assertTrue("Expected pitch for 日本(にっぽん)", nipponPitch.isNotEmpty())

            // 4. KANJIDIC2 lookup (single + batch)
            val kTaberu = dict.kanji("食")
            assertNotNull(kTaberu)
            assertTrue(kTaberu!!.meanings.any { it.contains("eat", ignoreCase = true) })
            assertNotNull(kTaberu.strokes)

            val kBatch = dict.kanjiBatch(listOf("図", "書", "館", "鬱", "あ"))
            assertEquals(4, kBatch.size)
            assertNotNull(kBatch["鬱"])
            assertNull(kBatch["あ"])

            // 5. Built-in DP sentence parser
            val parsed = dict.parseBuiltin("図書館で本を読みました", { _, _ -> WordStatus.UNKNOWN })
            val lemmas = parsed.words.map { it.lemma }
            assertTrue("Expected 図書館 in $lemmas", "図書館" in lemmas)
            assertTrue("Expected 読む in $lemmas", "読む" in lemmas)
            assertTrue("Expected 本 in $lemmas", "本" in lemmas)

            // 6. Longest match
            val lm = dict.longestMatch("図書館で読む", 0)
            assertNotNull(lm)
            assertEquals("図書館", lm!!.surface)
        }
    }

    // ------------------------------------------------------------------------------------------ Native JNI: Yomitan -> GDK2

    @Test
    fun importedDictionariesYomitanZipCompileLookupEnrichAndInstantDelete() = runTest {
        assumeTrue("Host libgaku_native.so not loaded", GakuNative.isLoaded)
        val tmpDir = Files.createTempDirectory("gaku_imported_gdk2_test").toFile()
        try {
            val bilingualZip = buildZip(
                "index.json" to """{"title":"Test Jitendex","revision":"2026.1","format":3,"targetLanguage":"en"}""",
                "term_bank_1.json" to """[
                    ["食べる","たべる","v1 vt","v1",100,[{"type":"structured-content","content":{"tag":"ul","content":[{"tag":"li","content":["to ",{"tag":"span","style":{"fontWeight":"bold"},"content":"eat"}]},{"tag":"li","content":{"tag":"ruby","content":["食事",{"tag":"rt","content":"しょくじ"}]}}]}}],1358280,"common"],
                    ["学校","がっこう","n","",80,["school"],1207610,"P"]
                ]""",
            )
            val monoZip = buildZip(
                "index.json" to """{"title":"テスト大辞林","revision":"1.0","format":3,"targetLanguage":"ja"}""",
                "term_bank_1.json" to """[
                    ["食べる","たべる","動バ下一","v1",50,["食物を口に入れ、かんで飲み込む。"],1,""]
                ]""",
            )
            val metaZip = buildZip(
                "index.json" to """{"title":"JPDB Freq & Pitch","revision":"2026","format":3}""",
                "term_meta_bank_1.json" to """[
                    ["食べる","freq",{"reading":"たべる","frequency":312}],
                    ["食べる","pitch",{"reading":"たべる","pitches":[{"position":2}]}],
                    ["日本","freq",{"reading":"にほん","frequency":85}],
                    ["日本","freq",{"reading":"にっぽん","frequency":410}]
                ]""",
            )

            val imported = ImportedDictionaries(tmpDir)
            try {
                val d1 = imported.import(ByteArrayInputStream(bilingualZip)) { _, _ -> }
                val d2 = imported.import(ByteArrayInputStream(monoZip)) { _, _ -> }
                val d3 = imported.import(ByteArrayInputStream(metaZip)) { _, _ -> }

                assertEquals("Test Jitendex", d1.title)
                assertFalse(d1.monolingual)
                assertEquals(2, d1.termCount)
                assertTrue("Expected non-zero .gdict size", d1.sizeBytes > 0L)
                assertTrue(File(tmpDir, "${d1.id}.gdict").isFile)

                assertTrue(d2.monolingual)
                assertEquals(1, d2.termCount)
                assertEquals(4, d3.termCount)
                assertTrue(imported.totalSizeBytes() >= d1.sizeBytes + d2.sizeBytes + d3.sizeBytes)

                // Term lookup + StructuredContent rendering
                val defs = imported.lookup("食べる", "たべる")
                assertEquals(2, defs.size)
                assertEquals("Test Jitendex", defs[0].dictionary)
                assertTrue(defs[0].glosses.any { it.contains("to eat") })
                assertEquals("テスト大辞林", defs[1].dictionary)
                assertTrue(defs[1].monolingual)

                // Frequency & pitch lookup from term_meta GDK2 pack
                assertEquals(312, imported.frequency("食べる", "たべる"))
                assertEquals(listOf(2), imported.lookupPitch("食べる", "たべる"))
                assertEquals(85, imported.frequency("日本", "にほん"))
                assertEquals(410, imported.frequency("日本", "にっぽん"))

                // Enrich respects language preference ("ja" puts monolingual first)
                val pt = ParsedText(
                    text = "食べる",
                    words = listOf(ParsedWord("食べる", 0, 3, lemma = "食べる", reading = "たべる")),
                    backend = "test",
                )
                val enrichedJa = imported.enrich(pt, "ja")
                assertEquals("テスト大辞林", enrichedJa.words.first().definitions.first().dictionary)
                val enrichedEn = imported.enrich(pt, "en")
                assertEquals("Test Jitendex", enrichedEn.words.first().definitions.first().dictionary)

                // Priority reorder & enable/disable toggle
                imported.move(d2.id, -1)
                assertEquals(listOf(d2.id, d1.id, d3.id), imported.list().map { it.id })

                imported.setEnabled(d2.id, false)
                val defsAfterDisable = imported.lookup("食べる", "たべる")
                assertEquals(1, defsAfterDisable.size)
                assertEquals("Test Jitendex", defsAfterDisable[0].dictionary)

                // Instant delete removes .gdict file immediately
                imported.delete(d1.id)
                assertFalse(File(tmpDir, "${d1.id}.gdict").exists())
                assertEquals(2, imported.list().size)
                assertTrue(imported.lookup("学校", "がっこう").isEmpty())
            } finally {
                imported.close()
            }

            // Re-open from catalog.json to verify persistence across restarts
            val reopened = ImportedDictionaries(tmpDir)
            try {
                assertEquals(2, reopened.list().size)
                assertEquals(312, reopened.frequency("食べる", "たべる"))
            } finally {
                reopened.close()
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun structuredContentRendersRubyAndListsCleanly() {
        val elem = JsonParser.parseString(
            """[{"type":"structured-content","content":{"tag":"ul","content":[{"tag":"li","content":["hello ",{"tag":"ruby","content":["漢",{"tag":"rt","content":"かん"}]}]}]}}]""",
        )
        val glosses = StructuredContent.glosses(elem)
        assertEquals(listOf("• hello 漢"), glosses)
    }

    private fun buildZip(vararg entries: Pair<String, String>): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            for ((name, body) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(body.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return bos.toByteArray()
    }

    private fun findAssetDictDir(): File {
        val candidates = listOf(
            File("src/main/assets/dict"),
            File("core/dictionary/src/main/assets/dict"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate core/dictionary/src/main/assets/dict from ${File(".").absolutePath}")
    }
}
