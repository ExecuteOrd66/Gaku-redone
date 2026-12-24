package app.gaku.ocrlitert

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Lightweight zero-dependency TFLite v3 FlatBuffer inspector that reads the primary subgraph's
 * input[0] and output[0] tensor shapes directly from an mmap-backed `.tflite` file or [ByteBuffer],
 * eliminating any need for the legacy `org.tensorflow.lite.Interpreter` API.
 */
object TfliteShapeInspector {

    data class ModelShapes(
        val inputShape: IntArray,
        val outputShape: IntArray,
    )

    fun readShapes(file: File): ModelShapes = RandomAccessFile(file, "r").use { raf ->
        val mapped = raf.channel.map(FileChannel.MapMode.READ_ONLY, 0L, raf.length())
        readShapes(mapped)
    }

    fun readShapes(source: ByteBuffer): ModelShapes {
        val buf = source.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        fun i32(off: Int): Int = buf.getInt(off)
        fun u16(off: Int): Int = buf.getShort(off).toInt() and 0xFFFF

        fun fieldOffset(tablePos: Int, fieldIdx: Int): Int {
            val vtable = tablePos - i32(tablePos)
            val vtableLen = u16(vtable)
            val slot = 4 + fieldIdx * 2
            if (slot >= vtableLen) return 0
            val rel = u16(vtable + slot)
            return if (rel != 0) tablePos + rel else 0
        }

        fun vecDataOffset(fieldPos: Int): Int = fieldPos + i32(fieldPos) + 4
        fun vecLength(fieldPos: Int): Int = i32(fieldPos + i32(fieldPos))
        fun tableElem(vecData: Int, idx: Int): Int {
            val p = vecData + idx * 4
            return p + i32(p)
        }

        fun readIntVec(fieldPos: Int): IntArray {
            if (fieldPos == 0) return IntArray(0)
            val len = vecLength(fieldPos)
            val data = vecDataOffset(fieldPos)
            return IntArray(len) { i -> i32(data + i * 4) }
        }

        val root = i32(0)
        // Model.subgraphs is field index 2
        val sgField = fieldOffset(root, 2)
        require(sgField != 0 && vecLength(sgField) > 0) { "TFLite model has no subgraphs" }
        val sg0 = tableElem(vecDataOffset(sgField), 0)

        // SubGraph: field 0 = tensors, field 1 = inputs, field 2 = outputs
        val tensorsField = fieldOffset(sg0, 0)
        require(tensorsField != 0) { "TFLite subgraph has no tensors" }
        val tensorsData = vecDataOffset(tensorsField)
        val inputs = readIntVec(fieldOffset(sg0, 1))
        val outputs = readIntVec(fieldOffset(sg0, 2))
        require(inputs.isNotEmpty() && outputs.isNotEmpty()) {
            "TFLite subgraph missing input/output tensor indices"
        }

        // Tensor.shape is field index 0
        val inTensor = tableElem(tensorsData, inputs[0])
        val outTensor = tableElem(tensorsData, outputs[0])
        val inShape = readIntVec(fieldOffset(inTensor, 0))
        val outShape = readIntVec(fieldOffset(outTensor, 0))
        require(inShape.isNotEmpty() && outShape.isNotEmpty()) {
            "TFLite model has empty input/output tensor shapes"
        }
        return ModelShapes(inShape, outShape)
    }
}
