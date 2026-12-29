package com.jarvis.assistant
import android.graphics.PointF
import android.content.Context
import android.graphics.Bitmap
import android.util.PointF
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.channels.FileChannel
import java.security.MessageDigest
import kotlin.math.hypot

/** Index fingertip tracking based on the 21 MediaPipe hand landmarks, not skin-colour pixels. */
class JarvisHandTracker(private val context: Context) : AutoCloseable {
    data class HandPoint(val indexX: Float, val indexY: Float, val isPinching: Boolean)

    companion object {
        private const val MODEL_URL = "https://huggingface.co/litert-community/MediaPipe-HandLandmarker-Full/resolve/main/hand_landmarker.task"
        private const val MODEL_SHA256 = "fbc2a30080c3c557093b5ddfc334698132eb341044ccee322ccf8bcf3607cde1"
        private const val MODEL_FILE = "hand_landmarker.task"
    }

    @Volatile private var landmarker: HandLandmarker? = null
    @Volatile private var initStarted = false

    fun initialize(callback: (Boolean, String) -> Unit) {
        if (landmarker != null) {
            callback(true, "Hazır")
            return
        }
        if (initStarted) return
        initStarted = true
        Thread({
            try {
                val file = ensureModelFile()
                val mapped = FileInputStream(file).use { input ->
                    input.channel.map(FileChannel.MapMode.READ_ONLY, 0, file.length())
                }
                val options = HandLandmarker.HandLandmarkerOptions.builder()
                    .setBaseOptions(BaseOptions.builder().setModelAssetBuffer(mapped).build())
                    .setRunningMode(RunningMode.IMAGE)
                    .setNumHands(1)
                    .setMinHandDetectionConfidence(0.55f)
                    .setMinHandPresenceConfidence(0.55f)
                    .setMinTrackingConfidence(0.50f)
                    .build()
                landmarker = HandLandmarker.createFromOptions(context, options)
                callback(true, "Hazır")
            } catch (e: Exception) {
                initStarted = false
                callback(false, e.message ?: "MediaPipe el modeli yüklenemedi.")
            }
        }, "JarvisHandModelLoader").apply { isDaemon = true; start() }
    }

    /** Call from a background thread. `bitmap` must not be recycled until this returns. */
    fun detect(bitmap: Bitmap): HandPoint? {
        val detector = landmarker ?: return null
        val result: HandLandmarkerResult = detector.detect(BitmapImageBuilder(bitmap).build())
        val landmarks = result.landmarks().firstOrNull() ?: return null
        if (landmarks.size <= 8) return null
        val indexTip = landmarks[8]  // index fingertip
        val thumbTip = landmarks[4]  // thumb fingertip
        val pinchDistance = hypot(
            (indexTip.x() - thumbTip.x()).toDouble(),
            (indexTip.y() - thumbTip.y()).toDouble()
        )
        return HandPoint(
            indexX = indexTip.x().coerceIn(0f, 1f),
            indexY = indexTip.y().coerceIn(0f, 1f),
            isPinching = pinchDistance < 0.055
        )
    }

    private fun ensureModelFile(): File {
        val target = File(context.filesDir, MODEL_FILE)
        if (target.isFile && target.length() > 1_000_000L && sha256(target) == MODEL_SHA256) return target
        if (target.exists()) target.delete()
        val partial = File(context.filesDir, "$MODEL_FILE.part")
        if (partial.exists()) partial.delete()
        val connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 120_000
            requestMethod = "GET"
            setRequestProperty("User-Agent", "JARVIS-Android/2.0")
        }
        try {
            connection.connect()
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("El modeli indirilemedi (HTTP ${connection.responseCode}).")
            }
            connection.inputStream.use { input -> FileOutputStream(partial).use { output -> input.copyTo(output, 32 * 1024) } }
        } finally { connection.disconnect() }
        if (sha256(partial) != MODEL_SHA256) {
            partial.delete()
            throw SecurityException("El modeli SHA-256 doğrulamasından geçmedi.")
        }
        if (!partial.renameTo(target)) {
            partial.copyTo(target, overwrite = true)
            partial.delete()
        }
        return target
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    override fun close() {
        try { landmarker?.close() } catch (_: Exception) {}
        landmarker = null
    }
}
