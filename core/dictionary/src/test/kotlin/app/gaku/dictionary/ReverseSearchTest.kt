package app.gaku.dictionary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ReverseSearchTest {

    private fun loadDictionary(): Dictionary? {
        val dictDir = File("src/main/assets/dict").takeIf { it.isDirectory }
            ?: File("core/dictionary/src/main/assets/dict").takeIf { it.isDirectory }
            ?: File("/home/antigravity/ExecuteOrd66/Gaku-redone/core/dictionary/src/main/assets/dict")
        val gdictFile = File(dictDir, "gaku.gdict")
        val deinflectFile = File(dictDir, "deinflect.dat")

        if (!gdictFile.isFile || !deinflectFile.isFile) return null
        val deinflector = Deinflector(deinflectFile.bufferedReader(Charsets.UTF_8))
        return Dictionary.openFile(gdictFile, deinflector)
    }

    @Test
    fun reverseSearchFindsEnglishGlossMatches() {
        val dict = loadDictionary() ?: return
        dict.use { d ->
            val results = d.reverseSearch("eat", maxResults = 20)
            println("[TEST] eat results: " + results.map { "${it.term} (${it.reading}): ${it.glosses.take(2)}" })
            assertTrue("Expected reverse search results for 'eat'", results.isNotEmpty())
            assertTrue("Expected 食べる or 食う among top results, got ${results.map { it.term }}", results.any { it.term == "食べる" || it.term == "食う" })
            val top = results.first()
            assertTrue("Expected gloss to contain eat", top.glosses.any { it.contains("eat", ignoreCase = true) })
        }
    }

    @Test
    fun reverseSearchVariousCommonEnglishWords() {
        val dict = loadDictionary() ?: return
        dict.use { d ->
            // 1. "water" -> 水 (みず)
            val waterResults = d.reverseSearch("water", maxResults = 10)
            assertTrue("Expected results for 'water'", waterResults.isNotEmpty())
            assertTrue("Expected 水 for water", waterResults.any { it.term == "水" && it.reading == "みず" })

            // 2. "cat" -> 猫 (ねこ)
            val catResults = d.reverseSearch("cat", maxResults = 10)
            assertTrue("Expected results for 'cat'", catResults.isNotEmpty())
            assertTrue("Expected 猫 for cat", catResults.any { it.term == "猫" })

            // 3. "to see" -> 見る (みる) - handles leading "to "
            val seeResults = d.reverseSearch("to see", maxResults = 10)
            assertTrue("Expected results for 'to see'", seeResults.isNotEmpty())
            assertTrue("Expected 見る for 'to see'", seeResults.any { it.term == "見る" })

            // 4. "school" -> 学校 (がっこう)
            val schoolResults = d.reverseSearch("school", maxResults = 10)
            assertTrue("Expected results for 'school'", schoolResults.isNotEmpty())
            assertTrue("Expected 学校 for 'school'", schoolResults.any { it.term == "学校" })

            // 5. Empty / whitespace returns empty list
            assertTrue(d.reverseSearch("").isEmpty())
            assertTrue(d.reverseSearch("   ").isEmpty())
        }
    }
}
