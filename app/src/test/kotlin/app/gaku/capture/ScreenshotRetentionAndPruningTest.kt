package app.gaku.capture

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.gaku.dictionary.UserDb
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScreenshotRetentionAndPruningTest {

    private lateinit var context: Context
    private lateinit var db: UserDb

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase("test_gaku_user.db")
        db = UserDb(context, "test_gaku_user.db")
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase("test_gaku_user.db")
    }

    @Test
    fun pruneOldScreenshotsClearsBlobsOlderThanRetentionThresholdWhilePreservingText() {
        val now = 1_700_000_000_000L // arbitrary fixed epoch timestamp
        val oneDayMs = 86_400_000L
        val fakeScreenshot = byteArrayOf(1, 2, 3, 4, 5)

        // 1. Insert an entry from 10 days ago (older than 7-day retention)
        val tenDaysAgo = now - (10 * oneDayMs)
        db.writableDatabase.execSQL(
            "INSERT INTO history (ts, text, backend, ms, screenshot) VALUES (?, ?, ?, ?, ?)",
            arrayOf(tenDaysAgo, "十日前の文です。", "manga-ocr", 120L, fakeScreenshot),
        )

        // 2. Insert an entry from 3 days ago (within 7-day retention)
        val threeDaysAgo = now - (3 * oneDayMs)
        db.writableDatabase.execSQL(
            "INSERT INTO history (ts, text, backend, ms, screenshot) VALUES (?, ?, ?, ?, ?)",
            arrayOf(threeDaysAgo, "三日前の文です。", "manga-ocr", 95L, fakeScreenshot),
        )

        // 3. Insert an entry from 1 hour ago
        val oneHourAgo = now - 3_600_000L
        db.writableDatabase.execSQL(
            "INSERT INTO history (ts, text, backend, ms, screenshot) VALUES (?, ?, ?, ?, ?)",
            arrayOf(oneHourAgo, "さっきの文です。", "manga-ocr", 80L, fakeScreenshot),
        )

        // Before pruning: all 3 have non-null screenshots
        val beforeList = db.history(10)
        assertEquals(3, beforeList.size)
        assertTrue(beforeList.all { it.screenshotBytes != null })

        // Prune with 7-day retention: exactly 1 old screenshot should be cleared
        val prunedCount = db.pruneOldScreenshots(retentionDays = 7, nowMs = now)
        assertEquals(1, prunedCount)

        // After pruning: verify data integrity
        val afterList = db.history(10)
        assertEquals(3, afterList.size)

        val itemTenDaysAgo = afterList.first { it.text == "十日前の文です。" }
        assertNull("Screenshot older than 7 days should be cleared (NULL)", itemTenDaysAgo.screenshotBytes)
        assertEquals("Text must be preserved", "十日前の文です。", itemTenDaysAgo.text)
        assertEquals("Backend must be preserved", "manga-ocr", itemTenDaysAgo.backend)
        assertEquals("Latency must be preserved", 120L, itemTenDaysAgo.ms)
        assertEquals("Timestamp must be preserved", tenDaysAgo, itemTenDaysAgo.timestamp)

        val itemThreeDaysAgo = afterList.first { it.text == "三日前の文です。" }
        assertNotNull("Screenshot within 7 days must remain intact", itemThreeDaysAgo.screenshotBytes)
        assertEquals("Text must be preserved", "三日前の文です。", itemThreeDaysAgo.text)

        val itemRecent = afterList.first { it.text == "さっきの文です。" }
        assertNotNull("Recent screenshot must remain intact", itemRecent.screenshotBytes)
    }

    @Test
    fun pruneWithZeroOrNegativeRetentionDoesNotPruneScreenshots() {
        val now = 1_700_000_000_000L
        val fakeScreenshot = byteArrayOf(9, 8, 7)

        val thirtyDaysAgo = now - (30 * 86_400_000L)
        db.writableDatabase.execSQL(
            "INSERT INTO history (ts, text, backend, ms, screenshot) VALUES (?, ?, ?, ?, ?)",
            arrayOf(thirtyDaysAgo, "昔の文", "manga-ocr", 100L, fakeScreenshot),
        )

        // retentionDays = -1 means "Keep forever"
        val prunedForever = db.pruneOldScreenshots(retentionDays = -1, nowMs = now)
        assertEquals(0, prunedForever)
        assertNotNull(db.history(1).first().screenshotBytes)

        // retentionDays = 0 means disabled
        val prunedZero = db.pruneOldScreenshots(retentionDays = 0, nowMs = now)
        assertEquals(0, prunedZero)
        assertNotNull(db.history(1).first().screenshotBytes)
    }
}
