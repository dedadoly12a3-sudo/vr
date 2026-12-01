package com.brenpoly.cardboardxr

import android.content.Context
import android.graphics.Bitmap
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Native MediaPipe/BlazePalm-style two-stage inference port for the ONNX models shipped
 * with the original Unity project. The camera image is supplied by ARCore; no second
 * camera is opened while the AR session owns the camera.
 */
class HandTrackingEngine(context: Context) : AutoCloseable {
    data class Result(
        val landmarks: List<Pair<Float, Float>>,
        val pinchRatio: Float,
        val presence: Float,
        val handedness: Float
    )

    private val env = OrtEnvironment.getEnvironment()
    private val detector: OrtSession
    private val landmarker: OrtSession
    private val anchors = createAnchors()
    private var region: Region? = null
    private var lastDetectorSearchNs = 0L

    init {
        val sessions = createSessions(context)
        detector = sessions.first
        landmarker = sessions.second
    }

    private fun createSessions(context: Context): Pair<OrtSession, OrtSession> {
        val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(2)
            setInterOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        var detectorSession: OrtSession? = null
        var landmarkSession: OrtSession? = null
        try {
            val det = env.createSession(
                context.assets.open("models/hand_detector.onnx").use { it.readBytes() }, options
            )
            detectorSession = det
            val landmark = env.createSession(
                context.assets.open("models/hand_landmarks_detector.onnx").use { it.readBytes() }, options
            )
            landmarkSession = landmark
            require(det.inputNames.isNotEmpty() && det.outputNames.size >= 2) {
                "Palm detector ONNX graph has unexpected input/output tensors"
            }
            require(landmark.inputNames.isNotEmpty() && landmark.outputNames.size >= 3) {
                "Hand landmark ONNX graph has unexpected input/output tensors"
            }
            // Execute both bundled graphs once with zero input so unsupported tensor layouts or
            // damaged/incompatible models fail at startup instead of silently returning no hands.
            validateModel(det, DETECTOR_SIZE, longArrayOf(1, DETECTOR_SIZE.toLong(), DETECTOR_SIZE.toLong(), 3)) { outputs ->
                require(outputs.size >= 2 && outputs[0].size >= ANCHORS * 18 && outputs[1].size >= ANCHORS) {
                    "Palm detector ONNX output tensor sizes do not match the 2016-anchor decoder"
                }
            }
            validateModel(landmark, LANDMARK_SIZE, longArrayOf(1, LANDMARK_SIZE.toLong(), LANDMARK_SIZE.toLong(), 3)) { outputs ->
                require(outputs.size >= 3 && outputs[0].size >= 63 && outputs[1].isNotEmpty() && outputs[2].isNotEmpty()) {
                    "Hand landmark ONNX outputs do not contain 21 landmarks, presence and handedness"
                }
            }
            return det to landmark
        } catch (e: Exception) {
            try { detectorSession?.close() } catch (_: Exception) { }
            try { landmarkSession?.close() } catch (_: Exception) { }
            throw e
        } finally {
            options.close()
        }
    }

    private fun validateModel(
        session: OrtSession,
        inputSize: Int,
        shape: LongArray,
        validate: (List<FloatArray>) -> Unit
    ) {
        val count = inputSize * inputSize * 3
        val input = ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        repeat(count) { input.put(0f) }
        input.rewind()
        OnnxTensor.createTensor(env, input, shape).use { tensor ->
            session.run(mapOf(session.inputNames.first() to tensor)).use { result ->
                val outputs = (0 until result.size()).mapNotNull { index ->
                    result[index]?.value?.value?.let(::flatten)
                }
                validate(outputs)
            }
        }
    }

    @Synchronized
    fun process(bitmap: Bitmap): Result? {
        val width = bitmap.width
        val height = bitmap.height
        if (width < 2 || height < 2) return null
        if (region == null) {
            val now = System.nanoTime()
            if (lastDetectorSearchNs != 0L && now - lastDetectorSearchNs < DETECTOR_SEARCH_INTERVAL_NS) return null
            lastDetectorSearchNs = now
            val letterbox = Letterbox.fit(width, height, DETECTOR_SIZE)
            val input = sample(bitmap, DETECTOR_SIZE) { x, y ->
                val px = (x - letterbox.offsetX) / letterbox.scale
                val py = (y - letterbox.offsetY) / letterbox.scale
                px to py
            }
            val output = run(detector, input, longArrayOf(1, DETECTOR_SIZE.toLong(), DETECTOR_SIZE.toLong(), 3))
            val boxes = output.first
            val scores = output.second
            val palm = decodeBest(boxes, scores) ?: return null
            region = Region.fromPalm(palm, letterbox)
        }

        val current = region ?: return null
        val landmarkInput = sample(bitmap, LANDMARK_SIZE) { x, y ->
            current.cropToImage((x / LANDMARK_SIZE) to (y / LANDMARK_SIZE))
        }
        val outputs = runAll(landmarker, landmarkInput, longArrayOf(1, LANDMARK_SIZE.toLong(), LANDMARK_SIZE.toLong(), 3))
        val points = flatten(outputs.getOrNull(0) ?: return null)
        val presenceRaw = flatten(outputs.getOrNull(1) ?: return null).firstOrNull() ?: 0f
        val handedRaw = flatten(outputs.getOrNull(2) ?: return null).firstOrNull() ?: 0.5f
        val presence = if (presenceRaw !in 0f..1f) sigmoid(presenceRaw) else presenceRaw
        if (presence < 0.5f || points.size < 63) {
            region = null
            return null
        }

        val landmarks = ArrayList<Pair<Float, Float>>(21)
        for (i in 0 until 21) {
            val p = current.cropToImage((points[i * 3] / LANDMARK_SIZE) to (points[i * 3 + 1] / LANDMARK_SIZE))
            landmarks += (p.first / width).coerceIn(0f, 1f) to (p.second / height).coerceIn(0f, 1f)
        }
        region = Region.fromLandmarks(landmarks.map { it.first * width to it.second * height })
        val palmSpan = palmSpan(landmarks, width, height).coerceAtLeast(1f)
        val thumb = landmarks[4]
        val index = landmarks[8]
        val gap = distance(thumb.first * width, thumb.second * height, index.first * width, index.second * height)
        val handedness = if (handedRaw !in 0f..1f) sigmoid(handedRaw) else handedRaw
        return Result(landmarks, gap / palmSpan, presence, handedness)
    }

    private fun run(session: OrtSession, pixels: FloatArray, shape: LongArray): Pair<FloatArray, FloatArray> {
        val values = runAll(session, pixels, shape)
        return flatten(values.getOrNull(0) ?: return FloatArray(0) to FloatArray(0)) to
            flatten(values.getOrNull(1) ?: return FloatArray(0) to FloatArray(0))
    }

    private fun runAll(session: OrtSession, pixels: FloatArray, shape: LongArray): List<Any> {
        val inputName = session.inputNames.first()
        val direct = ByteBuffer.allocateDirect(pixels.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        direct.put(pixels)
        direct.rewind()
        OnnxTensor.createTensor(env, direct, shape).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { result ->
                return (0 until result.size()).mapNotNull { index -> result[index]?.value?.value }
            }
        }
    }

    private fun sample(bitmap: Bitmap, size: Int, mapPoint: (Float, Float) -> Pair<Float, Float>): FloatArray {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val out = FloatArray(size * size * 3)
        var k = 0
        for (y in 0 until size) for (x in 0 until size) {
            val p = mapPoint(x + 0.5f, y + 0.5f)
            val fx = p.first - 0.5f
            val fy = p.second - 0.5f
            val x0 = floor(fx).toInt(); val y0 = floor(fy).toInt()
            val tx = fx - x0; val ty = fy - y0
            var r = 0f; var g = 0f; var b = 0f
            for (dy in 0..1) for (dx in 0..1) {
                val xx = x0 + dx; val yy = y0 + dy
                if (xx !in 0 until bitmap.width || yy !in 0 until bitmap.height) continue
                val weight = (if (dx == 0) 1f - tx else tx) * (if (dy == 0) 1f - ty else ty)
                val c = pixels[yy * bitmap.width + xx]
                r += ((c shr 16) and 255) * weight
                g += ((c shr 8) and 255) * weight
                b += (c and 255) * weight
            }
            out[k++] = r / 255f; out[k++] = g / 255f; out[k++] = b / 255f
        }
        return out
    }

    private data class Letterbox(val scale: Float, val offsetX: Float, val offsetY: Float) {
        fun toImage(x: Float, y: Float) = ((x * DETECTOR_SIZE - offsetX) / scale) to ((y * DETECTOR_SIZE - offsetY) / scale)
        fun toImageSize(x: Float, y: Float) = (x * DETECTOR_SIZE / scale) to (y * DETECTOR_SIZE / scale)
        companion object {
            fun fit(w: Int, h: Int, size: Int): Letterbox {
                val s = size.toFloat() / max(w, h)
                return Letterbox(s, (size - w * s) / 2f, (size - h * s) / 2f)
            }
        }
    }

    private data class Palm(val centerX: Float, val centerY: Float, val width: Float, val height: Float, val wristX: Float, val wristY: Float, val knuckleX: Float, val knuckleY: Float)
    private data class Region(val cx: Float, val cy: Float, val size: Float, val rotation: Float) {
        fun cropToImage(p: Pair<Float, Float>): Pair<Float, Float> {
            val x = (p.first - 0.5f) * size; val y = (p.second - 0.5f) * size
            return cx + cos(rotation) * x - sin(rotation) * y to cy + sin(rotation) * x + cos(rotation) * y
        }
        companion object {
            fun fromPalm(p: Palm, lb: Letterbox): Region {
                val c = lb.toImage(p.centerX, p.centerY)
                val s = lb.toImageSize(p.width, p.height)
                val wrist = lb.toImage(p.wristX, p.wristY); val knuckle = lb.toImage(p.knuckleX, p.knuckleY)
                val angle = rotation(wrist, knuckle)
                return transform(c.first, c.second, s.first, s.second, angle, -0.5f, 2.6f)
            }
            fun fromLandmarks(points: List<Pair<Float, Float>>): Region {
                val angle = rotation(points[0], points[9])
                val ids = intArrayOf(0,1,2,3,5,6,9,10,13,14,17,18)
                var minX = Float.POSITIVE_INFINITY; var minY = Float.POSITIVE_INFINITY
                var maxX = Float.NEGATIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY
                ids.forEach { minX = min(minX, points[it].first); minY = min(minY, points[it].second); maxX = max(maxX, points[it].first); maxY = max(maxY, points[it].second) }
                val ax = (minX + maxX) / 2f; val ay = (minY + maxY) / 2f
                var uMinX = Float.POSITIVE_INFINITY; var uMinY = Float.POSITIVE_INFINITY
                var uMaxX = Float.NEGATIVE_INFINITY; var uMaxY = Float.NEGATIVE_INFINITY
                ids.forEach {
                    val dx = points[it].first - ax; val dy = points[it].second - ay
                    val ux = cos(-angle) * dx - sin(-angle) * dy; val uy = sin(-angle) * dx + cos(-angle) * dy
                    uMinX = min(uMinX, ux); uMinY = min(uMinY, uy); uMaxX = max(uMaxX, ux); uMaxY = max(uMaxY, uy)
                }
                val ux = (uMinX + uMaxX) / 2f; val uy = (uMinY + uMaxY) / 2f
                val cx = ax + cos(angle) * ux - sin(angle) * uy; val cy = ay + sin(angle) * ux + cos(angle) * uy
                return transform(cx, cy, uMaxX - uMinX, uMaxY - uMinY, angle, -0.1f, 2f)
            }
            private fun transform(cx: Float, cy: Float, w: Float, h: Float, angle: Float, shift: Float, scale: Float): Region {
                val shiftedY = h * shift
                return Region(cx - sin(angle) * shiftedY, cy + cos(angle) * shiftedY, max(w, h) * scale, angle)
            }
            private fun rotation(a: Pair<Float, Float>, b: Pair<Float, Float>): Float {
                val angle = Math.PI.toFloat() / 2f - atan2(-(b.second - a.second), b.first - a.first)
                return angle - 2f * Math.PI.toFloat() * floor((angle + Math.PI.toFloat()) / (2f * Math.PI.toFloat()))
            }
        }
    }

    private fun decodeBest(boxes: FloatArray, scores: FloatArray): Palm? {
        if (boxes.size < ANCHORS * 18 || scores.size < ANCHORS) return null
        var best = 0
        for (i in 1 until ANCHORS) if (scores[i] > scores[best]) best = i
        if (sigmoid(scores[best]) < 0.5f) return null
        val anchor = anchors[best]; val o = best * 18
        return Palm(anchor.first + boxes[o] / DETECTOR_SIZE, anchor.second + boxes[o + 1] / DETECTOR_SIZE,
            boxes[o + 2] / DETECTOR_SIZE, boxes[o + 3] / DETECTOR_SIZE,
            anchor.first + boxes[o + 4] / DETECTOR_SIZE, anchor.second + boxes[o + 5] / DETECTOR_SIZE,
            anchor.first + boxes[o + 8] / DETECTOR_SIZE, anchor.second + boxes[o + 9] / DETECTOR_SIZE)
    }

    private fun flatten(value: Any): FloatArray {
        val out = ArrayList<Float>()
        fun visit(v: Any?) {
            when (v) {
                is FloatArray -> v.forEach(out::add)
                is DoubleArray -> v.forEach { out.add(it.toFloat()) }
                is Array<*> -> v.forEach(::visit)
                is Number -> out.add(v.toFloat())
            }
        }
        visit(value)
        return out.toFloatArray()
    }

    private fun createAnchors(): List<Pair<Float, Float>> {
        val out = ArrayList<Pair<Float, Float>>(ANCHORS)
        listOf(24 to 2, 12 to 6).forEach { (grid, perCell) ->
            for (y in 0 until grid) for (x in 0 until grid) repeat(perCell) { out += (x + 0.5f) / grid to (y + 0.5f) / grid }
        }
        return out
    }

    private fun palmSpan(points: List<Pair<Float, Float>>, w: Int, h: Int): Float {
        val ids = intArrayOf(0, 5, 9, 13, 17)
        var sum = 0f; var count = 0
        for (i in ids.indices) for (j in i + 1 until ids.size) {
            val a = points[ids[i]]; val b = points[ids[j]]
            sum += distance(a.first * w, a.second * h, b.first * w, b.second * h); count++
        }
        return if (count > 0) sum / count else 1f
    }

    private fun distance(x1: Float, y1: Float, x2: Float, y2: Float) = sqrt((x1 - x2) * (x1 - x2) + (y1 - y2) * (y1 - y2))
    private fun sigmoid(x: Float) = (1f / (1f + exp(-x))).coerceIn(0f, 1f)

    override fun close() {
        try { detector.close() } finally { landmarker.close() }
    }

    companion object {
        private const val DETECTOR_SIZE = 192
        private const val LANDMARK_SIZE = 224
        private const val ANCHORS = 2016
        private const val DETECTOR_SEARCH_INTERVAL_NS = 200_000_000L
    }
}
