package com.michel.faces

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/** Face detection (ML Kit, offline) + face embeddings (FaceNet TFLite, offline). */
class FaceEngine(ctx: Context) {

    private val detector: FaceDetector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
            .setMinFaceSize(0.04f)
            .build()
    )

    private val modelBuffer: ByteBuffer
    private val interp: Interpreter
    val size: Int
    val dim: Int
    private val uint8: Boolean

    init {
        val bytes = ctx.assets.open("face.tflite").use { it.readBytes() }
        modelBuffer = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
        modelBuffer.put(bytes)
        modelBuffer.rewind()
        interp = Interpreter(modelBuffer, Interpreter.Options().setNumThreads(4))
        val inShape = interp.getInputTensor(0).shape()
        size = if (inShape.size >= 3) inShape[1] else 160
        dim = interp.getOutputTensor(0).shape().last()
        uint8 = interp.getInputTensor(0).dataType() == DataType.UINT8
    }

    fun detect(bmp: Bitmap): List<Face> =
        Tasks.await(detector.process(InputImage.fromBitmap(bmp, 0)))

    /** Square crop around the face, turned upright. [margin] > 1 adds space around the face. */
    fun crop(src: Bitmap, box: Rect, roll: Float, out: Int, margin: Float = 1f): Bitmap {
        val side = max(box.width(), box.height()) * margin
        val m = Matrix()
        m.postTranslate(-box.exactCenterX(), -box.exactCenterY())
        if (abs(roll) > 4f) m.postRotate(roll)
        m.postScale(out / side, out / side)
        m.postTranslate(out / 2f, out / 2f)
        val dst = Bitmap.createBitmap(out, out, Bitmap.Config.ARGB_8888)
        val cv = Canvas(dst)
        cv.drawColor(Color.BLACK)
        cv.drawBitmap(src, m, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        return dst
    }

    @Synchronized
    fun embed(face: Bitmap): FloatArray {
        val s = size
        val img = if (face.width == s && face.height == s) face else Bitmap.createScaledBitmap(face, s, s, true)
        val px = IntArray(s * s)
        img.getPixels(px, 0, s, 0, 0, s, s)
        val input: ByteBuffer
        if (uint8) {
            input = ByteBuffer.allocateDirect(s * s * 3).order(ByteOrder.nativeOrder())
            for (p in px) {
                input.put(((p shr 16) and 0xFF).toByte())
                input.put(((p shr 8) and 0xFF).toByte())
                input.put((p and 0xFF).toByte())
            }
        } else {
            val n = s * s * 3
            val f = FloatArray(n)
            var i = 0
            for (p in px) {
                f[i++] = ((p shr 16) and 0xFF).toFloat()
                f[i++] = ((p shr 8) and 0xFF).toFloat()
                f[i++] = (p and 0xFF).toFloat()
            }
            // FaceNet "prewhiten": zero mean, unit variance
            var mean = 0.0
            for (v in f) mean += v
            mean /= n
            var sq = 0.0
            for (v in f) sq += (v - mean) * (v - mean)
            val std = max(sqrt(sq / n), 1.0 / sqrt(n.toDouble()))
            input = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder())
            for (v in f) input.putFloat(((v - mean) / std).toFloat())
        }
        input.rewind()
        if (img !== face) img.recycle()
        val out = Array(1) { FloatArray(dim) }
        interp.run(input, out)
        return normalize(out[0])
    }

    companion object {
        fun normalize(v: FloatArray): FloatArray {
            var s = 0f
            for (x in v) s += x * x
            val n = sqrt(s).coerceAtLeast(1e-6f)
            for (i in v.indices) v[i] /= n
            return v
        }

        fun decode(cr: ContentResolver, uri: Uri, maxSide: Int): Bitmap? = try {
            val b = ImageDecoder.decodeBitmap(ImageDecoder.createSource(cr, uri)) { d, info, _ ->
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val s = max(info.size.width, info.size.height)
                var sample = 1
                while (s / (sample * 2) >= maxSide) sample *= 2
                if (s / sample > maxSide * 1.6f) sample *= 2
                d.setTargetSampleSize(sample)
            }
            toArgb(b)
        } catch (t: Throwable) {
            null
        }

        fun toArgb(b: Bitmap): Bitmap {
            if (b.config == Bitmap.Config.ARGB_8888) return b
            val c = b.copy(Bitmap.Config.ARGB_8888, false)
            b.recycle()
            return c
        }

        /** Higher = sharper (variance of the Laplacian). */
        fun sharpness(b: Bitmap): Float {
            val w = b.width
            val h = b.height
            if (w < 3 || h < 3) return 0f
            val px = IntArray(w * h)
            b.getPixels(px, 0, w, 0, 0, w, h)
            val g = IntArray(w * h)
            for (i in px.indices) {
                val p = px[i]
                g[i] = (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
            }
            var sum = 0.0
            var sq = 0.0
            var n = 0
            for (y in 1 until h - 1) for (x in 1 until w - 1) {
                val i = y * w + x
                val lap = (g[i - 1] + g[i + 1] + g[i - w] + g[i + w] - 4 * g[i]).toDouble()
                sum += lap
                sq += lap * lap
                n++
            }
            val mean = sum / n
            return (sq / n - mean * mean).toFloat()
        }

        /** 64-bit difference hash, for spotting duplicate photos. */
        fun dhash(b: Bitmap): Long {
            val s = Bitmap.createScaledBitmap(b, 9, 8, true)
            var h = 0L
            for (y in 0 until 8) for (x in 0 until 8) {
                if (lum(s.getPixel(x, y)) > lum(s.getPixel(x + 1, y))) h = h or (1L shl (y * 8 + x))
            }
            if (s !== b) s.recycle()
            return h
        }

        private fun lum(p: Int) = ((p shr 16) and 0xFF) * 3 + ((p shr 8) and 0xFF) * 6 + (p and 0xFF)

        fun hamming(a: Long, b: Long) = java.lang.Long.bitCount(a xor b)
    }
}
