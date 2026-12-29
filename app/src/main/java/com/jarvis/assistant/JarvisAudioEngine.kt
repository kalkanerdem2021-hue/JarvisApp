package com.jarvis.assistant

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import androidx.core.content.ContextCompat
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlin.math.sqrt

/**
 * One microphone pipeline does both Turkish speech recognition and double-clap detection.
 * This deliberately runs only while the main app is in the foreground. The Turkish Vosk
 * model is downloaded once to private app storage and checked against its SHA-256 hash.
 */
class JarvisAudioEngine(
    private val context: Context,
    private val onCommand: (String) -> Unit,
    private val onStatus: (String) -> Unit
) {
    companion object {
        private const val SAMPLE_RATE = 16_000
        private const val MODEL_NAME = "vosk-model-small-tr-0.3"
        private const val MODEL_URL = "https://huggingface.co/localstack/vosk-models/resolve/main/vosk-model-small-tr-0.3.zip"
        private const val MODEL_SHA256 = "8c8d07cec1bce31add14967c16891c84152cdf76d391e33c08278119b9ea96e5"
    }

    @Volatile private var running = false
    @Volatile private var paused = true
    @Volatile private var armedForCommand = false
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var worker: Thread? = null
    private var lastClapAt = 0L
    private var lastPeakAt = 0L

    fun startOrResume() {
        val existing = worker
        if (existing != null && existing.isAlive) {
            paused = false
            onStatus("JARVIS DİNLİYOR · ÇİFT ALKIŞ")
            return
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            onStatus("MİKROFON İZNİ GEREKLİ")
            return
        }
        running = true
        paused = false
        worker = Thread({ runRecognitionLoop() }, "JarvisVoiceEngine").apply {
            isDaemon = true
            start()
        }
    }

    /** Stops reading microphone samples while the app is not foregrounded or Jarvis speaks. */
    fun pause() {
        paused = true
    }

    fun armForCommand() {
        armedForCommand = true
        onStatus("KOMUTUNU DİNLEYİYORUM")
    }

    fun stop() {
        running = false
        paused = true
        try { recorder?.stop() } catch (_: Exception) {}
        try { worker?.interrupt() } catch (_: Exception) {}
    }

    private fun runRecognitionLoop() {
        var model: Model? = null
        var recognizer: Recognizer? = null
        var localRecorder: AudioRecord? = null
        try {
            onStatus("İLK KURULUM: TÜRKÇE SES MODELİ HAZIRLANIYOR")
            val modelDirectory = ensureModelDownloaded()
            if (!running) return
            model = Model(modelDirectory.absolutePath)
            recognizer = Recognizer(model, SAMPLE_RATE.toFloat())

            val minimumBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minimumBuffer <= 0) throw IllegalStateException("Bu cihazda 16 kHz mikrofon akışı açılamadı.")
            localRecorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minimumBuffer * 2, 8192)
            )
            if (localRecorder.state != AudioRecord.STATE_INITIALIZED) {
                throw IllegalStateException("Mikrofon başlatılamadı.")
            }
            recorder = localRecorder
            val buffer = ByteArray(4096) // 128 ms, 16 kHz mono PCM-16
            var isRecording = false
            onStatus("JARVIS DİNLİYOR · ÇİFT ALKIŞ")

            while (running) {
                if (paused) {
                    if (isRecording) {
                        try { localRecorder.stop() } catch (_: Exception) {}
                        isRecording = false
                    }
                    try { Thread.sleep(100L) } catch (_: InterruptedException) { if (!running) break }
                    continue
                }
                if (!isRecording) {
                    localRecorder.startRecording()
                    isRecording = true
                }
                val bytesRead = localRecorder.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                if (bytesRead <= 0) continue
                if (paused || !running) continue

                detectDoubleClap(buffer, bytesRead)
                val isFinal = recognizer.acceptWaveForm(buffer, bytesRead)
                if (isFinal) {
                    val text = parseRecognizedText(recognizer.result)
                    if (text.isNotBlank()) handleRecognizedText(text)
                } else {
                    // Wake-word detection is based on final utterances so partial fragments do not
                    // trigger actions. Vosk still processes audio continuously while the app is open.
                    parseRecognizedText(recognizer.partialResult) // keep result JSON validation uniform
                }
            }
        } catch (_: InterruptedException) {
            // Normal shutdown.
        } catch (e: Exception) {
            if (running) onStatus("SES MOTORU HATASI: ${e.message ?: "mikrofon açılamadı"}")
        } finally {
            try { localRecorder?.let { if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) it.stop() } } catch (_: Exception) {}
            try { localRecorder?.release() } catch (_: Exception) {}
            recorder = null
            try { recognizer?.close() } catch (_: Exception) {}
            try { model?.close() } catch (_: Exception) {}
            if (worker === Thread.currentThread()) worker = null
        }
    }

    private fun parseRecognizedText(json: String): String = try {
        JSONObject(json).optString("text", "").trim()
    } catch (_: Exception) { "" }

    private fun handleRecognizedText(rawText: String) {
        val text = rawText.lowercase(Locale("tr", "TR")).trim()
        if (text.isBlank()) return
        val wakeRegex = Regex("\\b(hey\\s+)?(jarvis|carvis|çarvis|cervis)\\b", RegexOption.IGNORE_CASE)
        if (wakeRegex.containsMatchIn(text)) {
            val command = wakeRegex.replace(text, " ").replace(Regex("\\s+"), " ").trim(' ', ',', '.', ':', ';')
            armedForCommand = false
            if (command.isBlank()) {
                armedForCommand = true
                onStatus("BUYUR, KOMUTUNU DİNLİYORUM")
            } else {
                onCommand(command)
            }
            return
        }
        if (armedForCommand) {
            armedForCommand = false
            onCommand(rawText.trim())
        }
    }

    private fun detectDoubleClap(pcm: ByteArray, length: Int) {
        var maxAmplitude = 0
        var sumSquares = 0.0
        var samples = 0
        var i = 0
        while (i + 1 < length) {
            val low = pcm[i].toInt() and 0xFF
            val high = pcm[i + 1].toInt()
            val sample = ((high shl 8) or low).toShort().toInt()
            val magnitude = kotlin.math.abs(sample)
            if (magnitude > maxAmplitude) maxAmplitude = magnitude
            sumSquares += sample.toDouble() * sample.toDouble()
            samples++
            i += 2
        }
        if (samples == 0) return
        val rms = sqrt(sumSquares / samples)
        val now = SystemClock.elapsedRealtime()
        // A brief high peak with lower average energy is more clap-like than ordinary speech.
        if (maxAmplitude < 22_000 || rms > maxAmplitude * 0.52 || now - lastPeakAt < 170L) return
        lastPeakAt = now
        val gap = now - lastClapAt
        if (lastClapAt != 0L && gap in 250L..950L) {
            lastClapAt = 0L
            armedForCommand = true
            onStatus("ÇİFT ALKIŞ ALGILANDI · KOMUTUNU SÖYLE")
        } else {
            lastClapAt = now
        }
    }

    private fun ensureModelDownloaded(): File {
        val modelDirectory = File(context.filesDir, MODEL_NAME)
        if (isUsableModel(modelDirectory)) return modelDirectory
        if (modelDirectory.exists()) modelDirectory.deleteRecursively()

        val archive = File(context.filesDir, "$MODEL_NAME.zip")
        val partial = File(context.filesDir, "$MODEL_NAME.zip.part")
        partial.delete()

        val connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 120_000
            requestMethod = "GET"
            setRequestProperty("User-Agent", "JARVIS-Android/2.0")
        }
        try {
            connection.connect()
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("Türkçe model indirilemedi (HTTP ${connection.responseCode}).")
            }
            BufferedInputStream(connection.inputStream).use { input ->
                BufferedOutputStream(FileOutputStream(partial)).use { output -> input.copyTo(output, 32 * 1024) }
            }
        } finally {
            connection.disconnect()
        }

        val actualHash = sha256(partial)
        if (!actualHash.equals(MODEL_SHA256, ignoreCase = true)) {
            partial.delete()
            throw SecurityException("Ses modeli doğrulaması başarısız oldu; indirilen dosya kullanılmadı.")
        }
        if (!partial.renameTo(archive)) {
            partial.copyTo(archive, overwrite = true)
            partial.delete()
        }

        // ZIP sağlayıcıları model klasörünü köke koyabilir veya fazladan bir klasörün içine sarabilir.
        // Bu yüzden dosyaları doğrudan filesDir'e açıp sabit bir yol varsaymıyoruz.
        val extractionRoot = File(context.filesDir, "$MODEL_NAME-extract")
        if (extractionRoot.exists()) extractionRoot.deleteRecursively()
        if (!extractionRoot.mkdirs()) throw IllegalStateException("Ses modeli için geçici klasör oluşturulamadı.")
        try {
            unzipSafely(archive, extractionRoot)
            val candidate = extractionRoot.walkTopDown().firstOrNull { isUsableModel(it) }
                ?: throw IllegalStateException("Türkçe ses modeli açıldı ancak gerekli am/conf/graph dosyaları bulunamadı.")
            candidate.copyRecursively(modelDirectory, overwrite = true)
            if (!isUsableModel(modelDirectory)) {
                modelDirectory.deleteRecursively()
                throw IllegalStateException("Türkçe ses modeli açıldı ancak dosyaları eksik.")
            }
        } finally {
            extractionRoot.deleteRecursively()
            archive.delete()
            partial.delete()
        }
        return modelDirectory
    }

    private fun isUsableModel(directory: File): Boolean {
        if (!directory.isDirectory) return false
        val am = File(directory, "am")
        val conf = File(directory, "conf")
        val graph = File(directory, "graph")
        return am.isDirectory && conf.isDirectory && graph.isDirectory &&
            am.walkTopDown().any { it.isFile } && conf.walkTopDown().any { it.isFile } &&
            graph.walkTopDown().any { it.isFile }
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

    private fun unzipSafely(zipFile: File, destination: File) {
        val destinationPath = destination.canonicalPath + File.separator
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val target = File(destination, entry.name)
                if (!target.canonicalPath.startsWith(destinationPath)) {
                    zip.closeEntry()
                    throw SecurityException("Model arşivinde geçersiz yol bulundu.")
                }
                if (entry.isDirectory) {
                    target.mkdirs()
                } else {
                    target.parentFile?.mkdirs()
                    BufferedOutputStream(FileOutputStream(target)).use { output -> zip.copyTo(output, 32 * 1024) }
                }
                zip.closeEntry()
            }
        }
    }
}
