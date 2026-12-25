package app.gaku.overlay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pure JVM coordinate pipeline tests verifying exact 0.0 px round-trip alignment from physical
 * screen pixels -> innerScreenRect (borderInset > 0) -> cropped capture bitmap -> OCR local box ->
 * RasterPitchRecolorEngine crop pixel bounds -> CaptureWindow rasterDestRect -> screen pixels,
 * plus furigana background sampling alignment via [mapViewRectToBitmapRect].
 */
class CoordinateAlignmentTest {

    @Test
    fun unitScale_withBorderInset_roundTripsWithZeroError() {
        val fullW = 1080
        val fullH = 2400
        val sx = 1f
        val sy = 1f
        val viewLeft = 100
        val viewTop = 420
        val viewRight = 980
        val viewBottom = 760
        val borderInset = 7 // e.g., 2dp @ 3.0x density -> 6 + 1 px

        val crop = computeCropBounds(viewLeft, viewTop, viewRight, viewBottom, borderInset, sx, sy, fullW, fullH)
        assertArrayEquals(intArrayOf(107, 427, 973, 753), crop)

        val bmpW = crop[2] - crop[0]
        val bmpH = crop[3] - crop[1]
        val cropOriginX = crop[0] / sx
        val cropOriginY = crop[1] / sy
        val dest = computeCropDestInView(crop[0], crop[1], crop[2], crop[3], viewLeft, viewTop, sx, sy)

        // Destination rect in CaptureWindow local coords must be inset by (+borderInset, +borderInset), NOT (0, 0).
        assertEquals(7f, dest[0], 1e-4f)
        assertEquals(7f, dest[1], 1e-4f)
        assertEquals((viewRight - viewLeft - borderInset).toFloat(), dest[2], 1e-4f)
        assertEquals((viewBottom - viewTop - borderInset).toFloat(), dest[3], 1e-4f)

        // Screen glyph box [350..390, 510..560]
        val screenL = 350f
        val screenT = 510f
        val screenR = 390f
        val screenB = 560f

        // 1. Position inside cropped capture bitmap
        val cropBoxL = screenL * sx - crop[0]
        val cropBoxT = screenT * sy - crop[1]
        val cropBoxR = screenR * sx - crop[0]
        val cropBoxB = screenB * sy - crop[1]

        // 2. CaptureWindow.toLocal -> local view coords
        val local = cropBoxToLocalCoords(cropBoxL, cropBoxT, cropBoxR, cropBoxB, cropOriginX, cropOriginY, viewLeft, viewTop, sx, sy)
        assertEquals(screenL - viewLeft, local[0], 1e-4f)
        assertEquals(screenT - viewTop, local[1], 1e-4f)
        assertEquals(screenR - viewLeft, local[2], 1e-4f)
        assertEquals(screenB - viewTop, local[3], 1e-4f)

        // 3. RasterPitchRecolorEngine inverse mapping back into cropBmp pixel bounds
        val recBounds = localBoxToCropPixelBounds(
            local[0], local[1], local[2], local[3],
            cropOriginX, cropOriginY, viewLeft, viewTop, sx, sy, bmpW, bmpH,
        )
        assertArrayEquals(intArrayOf(cropBoxL.toInt(), cropBoxT.toInt(), cropBoxR.toInt(), cropBoxB.toInt()), recBounds)

        // 4. Blitting overlayBmp into dest -> physical screen coordinates must match original glyph with 0.0 px error
        val topLeftOnScreen = mapCropPixelToScreen(
            recBounds[0].toFloat(), recBounds[1].toFloat(),
            viewLeft, viewTop, dest[0], dest[1], dest[2], dest[3], bmpW, bmpH,
        )
        val bottomRightOnScreen = mapCropPixelToScreen(
            recBounds[2].toFloat(), recBounds[3].toFloat(),
            viewLeft, viewTop, dest[0], dest[1], dest[2], dest[3], bmpW, bmpH,
        )
        assertEquals(screenL, topLeftOnScreen[0], 1e-4f)
        assertEquals(screenT, topLeftOnScreen[1], 1e-4f)
        assertEquals(screenR, bottomRightOnScreen[0], 1e-4f)
        assertEquals(screenB, bottomRightOnScreen[1], 1e-4f)
    }

    @Test
    fun nonUnitScale_075_roundTripsWithZeroError() {
        val sw = 1200
        val sh = 2400
        val sx = 0.75f
        val sy = 0.75f
        val fullW = (sw * sx).toInt() // 900
        val fullH = (sh * sy).toInt() // 1800
        val viewLeft = 100
        val viewTop = 300
        val viewRight = 900
        val viewBottom = 700
        val borderInset = 9

        // Note: (100 + 9) * 0.75 = 81.75 -> rounds to 82 -> 82 / 0.75 = 109.333336 (fractional float origin!)
        val crop = computeCropBounds(viewLeft, viewTop, viewRight, viewBottom, borderInset, sx, sy, fullW, fullH)
        assertArrayEquals(intArrayOf(82, 232, 668, 518), crop)

        val bmpW = crop[2] - crop[0]
        val bmpH = crop[3] - crop[1]
        val cropOriginX = crop[0] / sx
        val cropOriginY = crop[1] / sy
        val dest = computeCropDestInView(crop[0], crop[1], crop[2], crop[3], viewLeft, viewTop, sx, sy)

        // Verify exact fractional destination rect avoids +/-0.5px Int truncation drift
        assertEquals(82f / 0.75f - viewLeft, dest[0], 1e-4f)
        assertEquals(232f / 0.75f - viewTop, dest[1], 1e-4f)
        assertEquals(668f / 0.75f - viewLeft, dest[2], 1e-4f)
        assertEquals(518f / 0.75f - viewTop, dest[3], 1e-4f)

        // Screen pixel (400, 500) -> capture pixel (300, 375) -> crop pixel (218, 143)
        val screenX = 400f
        val screenY = 500f
        val cropPx = screenX * sx - crop[0]
        val cropPy = screenY * sy - crop[1]

        // OCR box covering [cropPx..cropPx+30, cropPy..cropPy+24]
        val local = cropBoxToLocalCoords(
            cropPx, cropPy, cropPx + 30f, cropPy + 24f,
            cropOriginX, cropOriginY, viewLeft, viewTop, sx, sy,
        )
        assertEquals(screenX - viewLeft, local[0], 1e-3f)
        assertEquals(screenY - viewTop, local[1], 1e-3f)

        // Inverse box mapping back to crop pixels
        val recBounds = localBoxToCropPixelBounds(
            local[0], local[1], local[2], local[3],
            cropOriginX, cropOriginY, viewLeft, viewTop, sx, sy, bmpW, bmpH,
        )
        assertEquals(218, recBounds[0])
        assertEquals(143, recBounds[1])
        assertEquals(248, recBounds[2])
        assertEquals(167, recBounds[3])

        // Projecting crop pixel (cropPx, cropPy) via dest back to screen lands at exact (400, 500)
        val rendered = mapCropPixelToScreen(
            cropPx, cropPy,
            viewLeft, viewTop, dest[0], dest[1], dest[2], dest[3], bmpW, bmpH,
        )
        assertEquals(screenX, rendered[0], 1e-3f)
        assertEquals(screenY, rendered[1], 1e-3f)
    }

    @Test
    fun partiallyOffScreenClippedWindow_roundTripsWithZeroError() {
        val fullW = 1080
        val fullH = 2400
        val sx = 1f
        val sy = 1f
        // Window dragged partially past top-left screen boundary (FLAG_LAYOUT_NO_LIMITS)
        val viewLeft = -30
        val viewTop = -20
        val viewRight = 370
        val viewBottom = 280
        val borderInset = 7

        // innerLeft = -23 -> clipped to 0; innerTop = -13 -> clipped to 0
        val crop = computeCropBounds(viewLeft, viewTop, viewRight, viewBottom, borderInset, sx, sy, fullW, fullH)
        assertArrayEquals(intArrayOf(0, 0, 363, 273), crop)

        val bmpW = crop[2] - crop[0]
        val bmpH = crop[3] - crop[1]
        val cropOriginX = crop[0] / sx
        val cropOriginY = crop[1] / sy
        val dest = computeCropDestInView(crop[0], crop[1], crop[2], crop[3], viewLeft, viewTop, sx, sy)

        // Because crop was clipped to screen (0, 0), view-local dest origin is (+30, +20), NOT (+borderInset, +borderInset)!
        assertEquals(30f, dest[0], 1e-4f)
        assertEquals(20f, dest[1], 1e-4f)
        assertEquals(393f, dest[2], 1e-4f)
        assertEquals(293f, dest[3], 1e-4f)

        // Screen glyph at (120, 95) -> crop pixel (120, 95)
        val screenX = 120f
        val screenY = 95f
        val cropPx = screenX * sx - crop[0]
        val cropPy = screenY * sy - crop[1]

        val local = cropBoxToLocalCoords(
            cropPx, cropPy, cropPx + 20f, cropPy + 20f,
            cropOriginX, cropOriginY, viewLeft, viewTop, sx, sy,
        )
        assertEquals(150f, local[0], 1e-4f)
        assertEquals(115f, local[1], 1e-4f)

        val recBounds = localBoxToCropPixelBounds(
            local[0], local[1], local[2], local[3],
            cropOriginX, cropOriginY, viewLeft, viewTop, sx, sy, bmpW, bmpH,
        )
        assertArrayEquals(intArrayOf(120, 95, 140, 115), recBounds)

        val rendered = mapCropPixelToScreen(
            recBounds[0].toFloat(), recBounds[1].toFloat(),
            viewLeft, viewTop, dest[0], dest[1], dest[2], dest[3], bmpW, bmpH,
        )
        assertEquals(screenX, rendered[0], 1e-4f)
        assertEquals(screenY, rendered[1], 1e-4f)
    }

    @Test
    fun mapViewRectToBitmapRect_alignsFuriganaSamplingAndClampsEdges() {
        // Crop bitmap 300x100 placed at view-local dest [7..307, 7..107] (unit scale, borderInset=7)
        val inside = mapViewRectToBitmapRect(
            viewLeft = 27f, viewTop = 17f, viewRight = 67f, viewBottom = 37f,
            destLeft = 7f, destTop = 7f, destRight = 307f, destBottom = 107f,
            bmpWidth = 300, bmpHeight = 100,
        )
        assertNotNull(inside)
        assertArrayEquals(intArrayOf(20, 10, 60, 30), inside)

        // Non-unit scale: dest width 400 -> bmpWidth 300 (scaleX = 0.75), dest height 200 -> bmpHeight 150 (scaleY = 0.75)
        val scaled = mapViewRectToBitmapRect(
            viewLeft = 107f, viewTop = 47f, viewRight = 147f, viewBottom = 87f,
            destLeft = 7f, destTop = 7f, destRight = 407f, destBottom = 207f,
            bmpWidth = 300, bmpHeight = 150,
        )
        assertNotNull(scaled)
        assertArrayEquals(intArrayOf(75, 30, 105, 60), scaled)

        // Partially overlapping top-left border margin clamps cleanly to [0, 0]
        val partial = mapViewRectToBitmapRect(
            viewLeft = 2f, viewTop = 3f, viewRight = 15f, viewBottom = 17f,
            destLeft = 7f, destTop = 7f, destRight = 307f, destBottom = 107f,
            bmpWidth = 300, bmpHeight = 100,
        )
        assertNotNull(partial)
        assertArrayEquals(intArrayOf(0, 0, 8, 10), partial)

        // Completely outside above/left border margin returns null (empty after clamping)
        val outsideTop = mapViewRectToBitmapRect(
            viewLeft = 10f, viewTop = 0f, viewRight = 50f, viewBottom = 6f,
            destLeft = 7f, destTop = 7f, destRight = 307f, destBottom = 107f,
            bmpWidth = 300, bmpHeight = 100,
        )
        assertNull(outsideTop)

        // Completely outside bottom/right returns null
        val outsideRight = mapViewRectToBitmapRect(
            viewLeft = 308f, viewTop = 20f, viewRight = 340f, viewBottom = 40f,
            destLeft = 7f, destTop = 7f, destRight = 307f, destBottom = 107f,
            bmpWidth = 300, bmpHeight = 100,
        )
        assertNull(outsideRight)
    }

    @Test
    fun mapViewRectToBitmapRect_outArrayOverload_matchesAllocatingVariant() {
        val out = IntArray(4)
        val ok = mapViewRectToBitmapRect(
            viewLeft = 107f, viewTop = 47f, viewRight = 147f, viewBottom = 87f,
            destLeft = 7f, destTop = 7f, destRight = 407f, destBottom = 207f,
            bmpWidth = 300, bmpHeight = 150,
            out = out,
        )
        org.junit.Assert.assertTrue(ok)
        assertArrayEquals(intArrayOf(75, 30, 105, 60), out)

        val empty = mapViewRectToBitmapRect(
            viewLeft = 10f, viewTop = 0f, viewRight = 50f, viewBottom = 6f,
            destLeft = 7f, destTop = 7f, destRight = 307f, destBottom = 107f,
            bmpWidth = 300, bmpHeight = 100,
            out = out,
        )
        org.junit.Assert.assertFalse(empty)
    }
}
