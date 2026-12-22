package com.example.truckqueuealarm

import android.content.Context
import android.graphics.Bitmap
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

enum class TargetCategory(val displayRo: String) {
    PERSON("Persoană"),
    VEHICLE("Auto"),
    ANIMAL("Animal")
}

data class Detection(
    val category: TargetCategory,
    val rawLabel: String,
    val confidence: Float,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val matched: Boolean = false
)

class ObjectDetectorHelper {

    private var interpreter: Interpreter? = null
    private var labels: List<String> = emptyList()
    private var labelOffset = 0
    private var inputW = 300
    private var inputH = 300
    private var inputDataType = DataType.UINT8
    private var inputBuffer: ByteBuffer? = null
    private var pixelBuffer: IntArray? = null
    private var maxDetections = 10
    private var hasNumDetections = true
    private var closed = false

    @Synchronized
    fun initialize(context: Context): String? {
        if (closed) return "Detector închis"
        if (interpreter != null) return null
        return try {
            labels = context.assets.open("labelmap.txt").bufferedReader().use { it.readLines() }
                .map { it.trim() }
            labelOffset = if (labels.isNotEmpty() && labels[0] == "???") 1 else 0

            val modelBuffer = loadModelBuffer(context, "detect.tflite")
            val options = Interpreter.Options().apply { setNumThreads(4) }
            val interp = Interpreter(modelBuffer, options)

            val inTensor = interp.getInputTensor(0)
            val inShape = inTensor.shape()
            if (inShape.size != 4 || inShape[3] != 3) {
                interp.close()
                return "Formă intrare invalidă: ${inShape.contentToString()}"
            }
            inputH = inShape[1]
            inputW = inShape[2]
            inputDataType = inTensor.dataType()

            val bytesPerChannel = if (inputDataType == DataType.FLOAT32) 4 else 1
            inputBuffer = ByteBuffer.allocateDirect(inputH * inputW * 3 * bytesPerChannel).apply {
                order(ByteOrder.nativeOrder())
            }
            pixelBuffer = IntArray(inputW * inputH)

            if (interp.getOutputTensorCount() < 3) {
                interp.close()
                return "Modelul are prea puține ieșiri"
            }
            val locShape = interp.getOutputTensor(0).shape()
            if (locShape.size != 3 || locShape[2] != 4) {
                interp.close()
                return "Formă ieșire locații invalidă: ${locShape.contentToString()}"
            }
            maxDetections = locShape[1]
            hasNumDetections = interp.getOutputTensorCount() >= 4
            interpreter = interp
            null
        } catch (e: Exception) {
            e.message ?: "Eroare necunoscută la încărcarea modelului"
        }
    }

    @Synchronized
    fun detect(bitmap: Bitmap, minConfidence: Float): List<Detection> {
        if (closed) return emptyList()
        val interp = interpreter ?: return emptyList()
        val inBuf = inputBuffer ?: return emptyList()
        val pixels = pixelBuffer ?: return emptyList()

        val scaled = if (bitmap.width == inputW && bitmap.height == inputH) {
            bitmap
        } else {
            Bitmap.createScaledBitmap(bitmap, inputW, inputH, true)
        }
        scaled.getPixels(pixels, 0, inputW, 0, 0, inputW, inputH)
        if (scaled !== bitmap) scaled.recycle()

        inBuf.rewind()
        if (inputDataType == DataType.FLOAT32) {
            for (p in pixels) {
                inBuf.putFloat((((p shr 16) and 0xFF) - 127.5f) / 127.5f)
                inBuf.putFloat((((p shr 8) and 0xFF) - 127.5f) / 127.5f)
                inBuf.putFloat(((p and 0xFF) - 127.5f) / 127.5f)
            }
        } else {
            for (p in pixels) {
                inBuf.put(((p shr 16) and 0xFF).toByte())
                inBuf.put(((p shr 8) and 0xFF).toByte())
                inBuf.put((p and 0xFF).toByte())
            }
        }

        val locations = Array(1) { Array(maxDetections) { FloatArray(4) } }
        val classes = Array(1) { FloatArray(maxDetections) }
        val scores = Array(1) { FloatArray(maxDetections) }
        val numDetections = FloatArray(1)

        val outputs = mutableMapOf<Int, Any>(
            0 to locations,
            1 to classes,
            2 to scores
        )
        if (hasNumDetections) {
            outputs[3] = numDetections
        }

        interp.runForMultipleInputsOutputs(arrayOf<Any>(inBuf), outputs)

        val count = if (hasNumDetections) {
            numDetections[0].toInt().coerceIn(0, maxDetections)
        } else {
            maxDetections
        }

        val results = mutableListOf<Detection>()
        for (i in 0 until count) {
            val score = scores[0][i]
            if (score < minConfidence) continue

            val labelIdx = classes[0][i].toInt() + labelOffset
            val rawLabel = if (labelIdx in labels.indices) labels[labelIdx].lowercase() else ""
            val category = mapCategory(rawLabel) ?: continue

            val box = locations[0][i]
            val top = box[0].coerceIn(0f, 1f)
            val left = box[1].coerceIn(0f, 1f)
            val bottom = box[2].coerceIn(0f, 1f)
            val right = box[3].coerceIn(0f, 1f)
            if (right <= left || bottom <= top) continue

            results.add(Detection(category, rawLabel, score, left, top, right, bottom))
        }

        return results.sortedByDescending { it.confidence }
    }

    @Synchronized
    fun close() {
        closed = true
        try {
            interpreter?.close()
        } catch (_: Exception) {
        }
        interpreter = null
    }

    private fun mapCategory(rawLabel: String): TargetCategory? = when (rawLabel) {
        "person" -> TargetCategory.PERSON
        "car", "truck", "bus", "motorcycle", "bicycle", "train" -> TargetCategory.VEHICLE
        "bird", "cat", "dog", "horse", "sheep", "cow", "elephant", "bear", "zebra", "giraffe" ->
            TargetCategory.ANIMAL
        else -> null
    }

    private fun loadModelBuffer(context: Context, assetName: String): ByteBuffer {
        return try {
            context.assets.openFd(assetName).use { afd ->
                FileInputStream(afd.fileDescriptor).use { fis ->
                    fis.channel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.length)
                }
            }
        } catch (_: Exception) {
            context.assets.open(assetName).use { input ->
                val bytes = input.readBytes()
                ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).apply {
                    put(bytes)
                    rewind()
                }
            }
        }
    }
}
