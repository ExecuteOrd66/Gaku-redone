package app.gaku.ocrlitert

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TfliteShapeInspectorTest {

    private fun repoRoot(): File {
        var dir: File = File(System.getProperty("user.dir") ?: ".")
        while (dir.parentFile != null && !File(dir, "settings.gradle.kts").exists()) {
            dir = dir.parentFile!!
        }
        return dir
    }

    @Test
    fun readsExactTensorShapesFromOptimizedBalancedFp16AndUltraLiteModels() {
        val stdDir = File(repoRoot(), "app/src/standard/assets/models")
        val detFp16 = File(stdDir, "ppocrv6_small_det_736_fp16.tflite")
        val recFp16 = File(stdDir, "ppocrv6_small_rec_640_jp_fp16.tflite")
        assertTrue(detFp16.isFile)
        assertTrue(recFp16.isFile)

        val detShapes = TfliteShapeInspector.readShapes(detFp16)
        assertArrayEquals(intArrayOf(1, 736, 736, 3), detShapes.inputShape)
        assertArrayEquals(intArrayOf(1, 736, 736, 1), detShapes.outputShape)

        val recShapes = TfliteShapeInspector.readShapes(recFp16)
        assertArrayEquals(intArrayOf(1, 48, 640, 3), recShapes.inputShape)
        assertArrayEquals(intArrayOf(1, 80, 7732), recShapes.outputShape)

        val tinyDet = File(repoRoot(), "tools/ocr_optimizer/out/ppocrv6_tiny_det_640_fp16.tflite")
        if (tinyDet.isFile) {
            val tinyShapes = TfliteShapeInspector.readShapes(tinyDet)
            assertArrayEquals(intArrayOf(1, 640, 640, 3), tinyShapes.inputShape)
            assertArrayEquals(intArrayOf(1, 640, 640, 1), tinyShapes.outputShape)
        }
    }
}
