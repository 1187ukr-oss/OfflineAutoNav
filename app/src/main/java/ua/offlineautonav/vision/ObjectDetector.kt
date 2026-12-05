package ua.offlineautonav.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import org.tensorflow.lite.Interpreter
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

data class RawDetection(val box: RectF, val classIndex: Int, val label: String, val score: Float)

/**
 * Edge AI детектор (TFLite, експорт YOLOv8/YOLO11: вихід [1, 4+nc, N], вхід [1, S, S, 3] float32).
 * Модель шукається у filesDir/models/detector.tflite, потім у assets/models/detector.tflite.
 * Класи — labels.txt (наприклад: speed_camera, cctv, speed_sign, sign_5_76).
 */
class ObjectDetector private constructor(
    private val interpreter: Interpreter,
    val labels: List<String>,
    private val inputSize: Int
) {
    private val input: ByteBuffer = ByteBuffer.allocateDirect(4 * inputSize * inputSize * 3).order(ByteOrder.nativeOrder())
    private val pixels = IntArray(inputSize * inputSize)
    private val outShape = interpreter.getOutputTensor(0).shape() // [1, C, N]
    private val output = Array(1) { Array(outShape[1]) { FloatArray(outShape[2]) } }

    /** Повертає рамки у нормалізованих координатах (0..1) вхідного bitmap. */
    @Synchronized
    fun detect(bitmap: Bitmap, minScore: Float = 0.35f): List<RawDetection> {
        val scaled = Bitmap.createScaledBitmap(bitmap, inputSize, inputSize, true)
        scaled.getPixels(pixels, 0, inputSize, 0, 0, inputSize, inputSize)
        if (scaled !== bitmap) scaled.recycle()
        input.rewind()
        for (p in pixels) {
            input.putFloat(((p shr 16) and 0xFF) / 255f)
            input.putFloat(((p shr 8) and 0xFF) / 255f)
            input.putFloat((p and 0xFF) / 255f)
        }
        input.rewind()
        interpreter.run(input, output)
        val channels = outShape[1]
        val n = outShape[2]
        val nc = channels - 4
        val res = ArrayList<RawDetection>()
        val o = output[0]
        for (i in 0 until n) {
            var best = -1
            var bestScore = minScore
            for (c in 0 until nc) {
                val s = o[4 + c][i]
                if (s > bestScore) { bestScore = s; best = c }
            }
            if (best < 0) continue
            var cx = o[0][i]
            var cy = o[1][i]
            var w = o[2][i]
            var h = o[3][i]
            if (cx > 1.5f || w > 1.5f) { // піксельні координати → нормалізовані
                cx /= inputSize; cy /= inputSize; w /= inputSize; h /= inputSize
            }
            res.add(RawDetection(RectF(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2), best, labels.getOrElse(best) { "class$best" }, bestScore))
        }
        return nms(res, 0.45f)
    }

    private fun nms(list: List<RawDetection>, iouThr: Float): List<RawDetection> {
        val sorted = list.sortedByDescending { it.score }.toMutableList()
        val keep = ArrayList<RawDetection>()
        while (sorted.isNotEmpty()) {
            val a = sorted.removeAt(0)
            keep.add(a)
            sorted.removeAll { it.classIndex == a.classIndex && iou(a.box, it.box) > iouThr }
        }
        return keep
    }

    private fun iou(a: RectF, b: RectF): Float {
        val ix = maxOf(0f, minOf(a.right, b.right) - maxOf(a.left, b.left))
        val iy = maxOf(0f, minOf(a.bottom, b.bottom) - maxOf(a.top, b.top))
        val inter = ix * iy
        val union = a.width() * a.height() + b.width() * b.height() - inter
        return if (union <= 0f) 0f else inter / union
    }

    fun close() = interpreter.close()

    companion object {
        fun load(context: Context, threads: Int): ObjectDetector? {
            return try {
                val dir = File(context.filesDir, "models")
                val file = File(dir, "detector.tflite")
                val buffer: MappedByteBuffer
                val labels: List<String>
                if (file.exists()) {
                    buffer = FileInputStream(file).channel.use { it.map(FileChannel.MapMode.READ_ONLY, 0, it.size()) }
                    val lf = File(dir, "labels.txt")
                    labels = if (lf.exists()) lf.readLines().map { it.trim() }.filter { it.isNotEmpty() } else emptyList()
                } else {
                    val afd = context.assets.openFd("models/detector.tflite")
                    buffer = FileInputStream(afd.fileDescriptor).channel.use {
                        it.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength)
                    }
                    labels = runCatching {
                        context.assets.open("models/labels.txt").bufferedReader().readLines().map { it.trim() }.filter { it.isNotEmpty() }
                    }.getOrDefault(emptyList())
                }
                val interp = Interpreter(buffer, Interpreter.Options().setNumThreads(threads))
                val inShape = interp.getInputTensor(0).shape()
                ObjectDetector(interp, labels, inShape[1])
            } catch (t: Throwable) {
                null
            }
        }
    }
}
