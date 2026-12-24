package com.jarvis.assistant

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.*
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.cos
import kotlin.math.sin

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private val BACKEND_URL = "https://jarvis-backend.kalkanerdem2021.workers.dev"

    private lateinit var hologramView: HologramView
    private lateinit var statusText: TextView
    private lateinit var transcriptText: TextView

    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var mediaPlayer: MediaPlayer? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(60, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private var isSpeaking = false
    private var isProcessing = false
    private var isListening = false
    private var awaitingCommand = false
    private var userStartedSpeaking = false

    private val NO_SPEECH_TIMEOUT_MS = 10_000L
    private val noSpeechTimeoutRunnable = Runnable {
        if (awaitingCommand && !userStartedSpeaking && !isSpeaking && !isProcessing) {
            awaitingCommand = false
            statusText.text = "\"JARVIS\" DEYİN VEYA DOKUNUN"
            hologramView.setActiveState(HologramView.State.IDLE)
            restartWakeWordListening(300)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } catch (_: Exception) {}

        setupUI()

        try {
            tts = TextToSpeech(this, this)
        } catch (_: Exception) {}
    }

    override fun onResume() {
        super.onResume()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED
        ) {
            restartWakeWordListening(500)
        }
    }

    override fun onPause() {
        super.onPause()
        stopListening()
        stopAllAudio()
    }

    private fun setupUI() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#020814"))
            setPadding(48, 80, 48, 80)
        }

        val title = TextView(this).apply {
            text = "J . A . R . V . I . S"
            textSize = 26f
            setTextColor(Color.parseColor("#00E5FF"))
            letterSpacing = 0.25f
            gravity = Gravity.CENTER
            typeface = Typeface.MONOSPACE
        }

        val hologramContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        hologramView = HologramView(this).apply {
            setOnClickListener {
                handleTap()
            }
        }
        hologramContainer.addView(hologramView)

        statusText = TextView(this).apply {
            text = "\"JARVIS\" DEYİN VEYA DOKUNUN"
            textSize = 15f
            setTextColor(Color.parseColor("#4FC3F7"))
            letterSpacing = 0.12f
            gravity = Gravity.CENTER
            typeface = Typeface.MONOSPACE
            setPadding(0, 24, 0, 16)
        }

        transcriptText = TextView(this).apply {
            text = "Sistem çevrimiçi."
            textSize = 16f
            setTextColor(Color.parseColor("#B3E5FC"))
            gravity = Gravity.CENTER
            minLines = 3
            setPadding(16, 12, 16, 24)
        }

        root.addView(title)
        root.addView(hologramContainer)
        root.addView(statusText)
        root.addView(transcriptText)
        setContentView(root)
    }

    private fun handleTap() {
        if (isProcessing) return

        if (isSpeaking) {
            stopAllAudio()
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 100)
            return
        }

        awaitingCommand = true
        statusText.text = "DİNLİYORUM..."
        hologramView.setActiveState(HologramView.State.LISTENING)
        startFreshListening()
    }

    private fun stopAllAudio() {
        isSpeaking = false
        try {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        } catch (_: Exception) {}
        mediaPlayer = null
        try {
            tts?.stop()
        } catch (_: Exception) {}
    }

    private fun stopListening() {
        isListening = false
        userStartedSpeaking = false
        mainHandler.removeCallbacks(noSpeechTimeoutRunnable)
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
            speechRecognizer = null
        } catch (_: Exception) {}
    }

    private fun restartWakeWordListening(delayMs: Long = 500) {
        mainHandler.postDelayed({
            if (!isSpeaking && !isProcessing && !isFinishing && !isDestroyed) {
                startFreshListening()
            }
        }, delayMs)
    }

    private fun startFreshListening() {
        if (isSpeaking || isProcessing) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) return

        stopListening()

        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            statusText.text = "SES TANIMA KULLANILAMIYOR"
            return
        }

        try {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
            speechRecognizer?.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    isListening = true
                    userStartedSpeaking = false
                    if (awaitingCommand) {
                        statusText.text = "DİNLİYORUM..."
                        hologramView.setActiveState(HologramView.State.LISTENING)
                        mainHandler.removeCallbacks(noSpeechTimeoutRunnable)
                        mainHandler.postDelayed(noSpeechTimeoutRunnable, NO_SPEECH_TIMEOUT_MS)
                    }
                }

                override fun onBeginningOfSpeech() {
                    userStartedSpeaking = true
                    mainHandler.removeCallbacks(noSpeechTimeoutRunnable)
                }

                override fun onRmsChanged(rmsdB: Float) {
                    if (awaitingCommand) {
                        hologramView.setAudioLevel(rmsdB)
                    }
                }

                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    if (awaitingCommand) {
                        statusText.text = "İŞLENİYOR..."
                    }
                }

                override fun onError(error: Int) {
                    stopListening()
                    if (!isSpeaking && !isProcessing) {
                        if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                            awaitingCommand = false
                            statusText.text = "\"JARVIS\" DEYİN VEYA DOKUNUN"
                            hologramView.setActiveState(HologramView.State.IDLE)
                        }
                        restartWakeWordListening(600)
                    }
                }

                override fun onResults(results: Bundle?) {
                    stopListening()
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val spoken = matches?.firstOrNull()?.trim() ?: ""
                    handleSpokenText(spoken)
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val partial = matches?.firstOrNull()?.trim() ?: ""
                    val lower = partial.lowercase(Locale("tr", "TR"))

                    if (partial.isNotEmpty() && awaitingCommand) {
                        userStartedSpeaking = true
                        mainHandler.removeCallbacks(noSpeechTimeoutRunnable)
                        transcriptText.text = partial
                    }

                    if (lower.contains("jarvis") || lower.contains("carvis") || lower.contains("çarvis")) {
                        mainHandler.post {
                            statusText.text = "DİNLİYORUM..."
                            hologramView.setActiveState(HologramView.State.LISTENING)
                        }
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "tr-TR")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }

            isListening = true
            speechRecognizer?.startListening(intent)
        } catch (_: Exception) {
            stopListening()
            restartWakeWordListening(1200)
        }
    }

    private fun handleSpokenText(spoken: String) {
        if (spoken.isBlank()) {
            awaitingCommand = false
            statusText.text = "\"JARVIS\" DEYİN VEYA DOKUNUN"
            hologramView.setActiveState(HologramView.State.IDLE)
            restartWakeWordListening(400)
            return
        }

        val lower = spoken.lowercase(Locale("tr", "TR"))
        val wakeDetected = lower.contains("jarvis") || lower.contains("carvis") || lower.contains("çarvis")

        if (wakeDetected) {
            val command = lower
                .replace("jarvis", "")
                .replace("carvis", "")
                .replace("çarvis", "")
                .trim()

            if (command.isNotEmpty()) {
                awaitingCommand = false
                askBackend(command)
            } else {
                awaitingCommand = true
                speakWithFallbackTTS("Buyurun efendim, sizi dinliyorum.")
            }
        } else if (awaitingCommand) {
            awaitingCommand = false
            askBackend(spoken)
        } else {
            restartWakeWordListening(400)
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            try {
                val trLocale = Locale("tr", "TR")
                tts?.language = trLocale

                val bestVoice = tts?.voices
                    ?.filter { it.locale.language == "tr" }
                    ?.maxByOrNull { (if (it.quality >= 400) 2 else 0) + (if (it.isNetworkConnectionRequired) 1 else 0) }
                if (bestVoice != null) {
                    tts?.voice = bestVoice
                }

                tts?.setPitch(0.90f)
                tts?.setSpeechRate(1.0f)

                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        isSpeaking = true
                        mainHandler.post {
                            statusText.text = "KONUŞUYOR..."
                            hologramView.setActiveState(HologramView.State.SPEAKING)
                        }
                    }

                    override fun onDone(utteranceId: String?) {
                        isSpeaking = false
                        mainHandler.post {
                            if (awaitingCommand) {
                                statusText.text = "DİNLİYORUM..."
                                hologramView.setActiveState(HologramView.State.LISTENING)
                            } else {
                                statusText.text = "\"JARVIS\" DEYİN VEYA DOKUNUN"
                                hologramView.setActiveState(HologramView.State.IDLE)
                            }
                            restartWakeWordListening(300)
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        isSpeaking = false
                        mainHandler.post {
                            statusText.text = "\"JARVIS\" DEYİN VEYA DOKUNUN"
                            hologramView.setActiveState(HologramView.State.IDLE)
                            restartWakeWordListening(500)
                        }
                    }
                })
            } catch (_: Exception) {}
        }
    }

    private fun askBackend(command: String) {
        isProcessing = true
        stopListening()
        statusText.text = "DÜŞÜNÜYOR..."
        transcriptText.text = "Sen: $command"
        hologramView.setActiveState(HologramView.State.THINKING)

        scope.launch {
            var replyText = "Yanıt alınamadı efendim."
            var audioBase64: String? = null

            withContext(Dispatchers.IO) {
                try {
                    val json = JSONObject().put("prompt", command).toString()
                    val body = json.toRequestBody("application/json".toMediaType())
                    val request = Request.Builder().url(BACKEND_URL).post(body).build()
                    httpClient.newCall(request).execute().use { response ->
                        val resBody = response.body?.string() ?: "{}"
                        val resJson = JSONObject(resBody)
                        replyText = resJson.optString("reply", "Yanıt alınamadı efendim.")
                        val audioVal = resJson.optString("audio", "")
                        if (audioVal.isNotBlank()) {
                            audioBase64 = audioVal
                        }
                    }
                } catch (e: Exception) {
                    replyText = "Sunucuya bağlanılamadı: ${e.message}"
                }
            }

            isProcessing = false
            transcriptText.text = replyText

            if (!audioBase64.isNullOrBlank()) {
                playElevenLabsAudio(audioBase64!!, replyText)
            } else {
                speakWithFallbackTTS(replyText)
            }
        }
    }

    private fun playElevenLabsAudio(base64Audio: String, fallbackText: String) {
        try {
            stopAllAudio()
            val audioBytes = Base64.decode(base64Audio, Base64.DEFAULT)
            val tempMp3 = File(cacheDir, "jarvis_reply.mp3")
            FileOutputStream(tempMp3).use { it.write(audioBytes) }

            isSpeaking = true
            statusText.text = "KONUŞUYOR..."
            hologramView.setActiveState(HologramView.State.SPEAKING)

            mediaPlayer = MediaPlayer().apply {
                setDataSource(tempMp3.absolutePath)
                setOnCompletionListener {
                    stopAllAudio()
                    mainHandler.post {
                        statusText.text = "\"JARVIS\" DEYİN VEYA DOKUNUN"
                        hologramView.setActiveState(HologramView.State.IDLE)
                        restartWakeWordListening(400)
                    }
                }
                setOnErrorListener { _, _, _ ->
                    stopAllAudio()
                    speakWithFallbackTTS(fallbackText)
                    true
                }
                prepare()
                start()
            }
        } catch (_: Exception) {
            stopAllAudio()
            speakWithFallbackTTS(fallbackText)
        }
    }

    private fun speakWithFallbackTTS(text: String) {
        try {
            val params = Bundle()
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, params, "JARVIS_REPLY")
        } catch (_: Exception) {
            isSpeaking = false
            statusText.text = "\"JARVIS\" DEYİN VEYA DOKUNUN"
            hologramView.setActiveState(HologramView.State.IDLE)
            restartWakeWordListening(600)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 100 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            restartWakeWordListening(300)
        } else {
            statusText.text = "MİKROFON İZNİ GEREKLİ"
        }
    }

    override fun onDestroy() {
        scope.cancel()
        stopListening()
        stopAllAudio()
        try { tts?.shutdown() } catch (_: Exception) {}
        super.onDestroy()
    }
}

class HologramView(context: Context) : View(context) {
    enum class State { IDLE, LISTENING, THINKING, SPEAKING }

    private var state = State.IDLE
    private var angle = 0f
    private var audioLevel = 0f

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    fun setActiveState(newState: State) {
        state = newState
    }

    fun setAudioLevel(rms: Float) {
        audioLevel = rms.coerceIn(0f, 12f)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val baseRadius = (minOf(width, height) * 0.28f) + (audioLevel * 4f)

        val speed = when (state) {
            State.IDLE -> 0.8f
            State.LISTENING -> 2.0f
            State.THINKING -> 4.5f
            State.SPEAKING -> 3.0f
        }
        angle = (angle + speed) % 360f

        val primaryColor = when (state) {
            State.IDLE -> Color.parseColor("#00B0FF")
            State.LISTENING -> Color.parseColor("#00E5FF")
            State.THINKING -> Color.parseColor("#2979FF")
            State.SPEAKING -> Color.parseColor("#80D8FF")
        }

        corePaint.shader = RadialGradient(
            cx, cy, baseRadius * 1.4f,
            intArrayOf(Color.argb(120, 0, 229, 255), Color.TRANSPARENT),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, baseRadius * 1.4f, corePaint)

        ringPaint.color = primaryColor
        ringPaint.strokeWidth = 6f
        val outerRect = RectF(cx - baseRadius * 1.15f, cy - baseRadius * 1.15f, cx + baseRadius * 1.15f, cy + baseRadius * 1.15f)
        for (i in 0 until 4) {
            canvas.drawArc(outerRect, angle + i * 90f, 55f, false, ringPaint)
        }

        ringPaint.strokeWidth = 3f
        ringPaint.alpha = 180
        val midRect = RectF(cx - baseRadius * 0.85f, cy - baseRadius * 0.85f, cx + baseRadius * 0.85f, cy + baseRadius * 0.85f)
        for (i in 0 until 6) {
            canvas.drawArc(midRect, -angle * 1.4f + i * 60f, 35f, false, ringPaint)
        }

        ringPaint.alpha = 255
        ringPaint.strokeWidth = 8f
        canvas.drawCircle(cx, cy, baseRadius * 0.45f, ringPaint)

        corePaint.shader = null
        corePaint.color = primaryColor
        for (i in 0 until 8) {
            val rad = Math.toRadians((angle * 1.2 + i * 45).toDouble())
            val px = cx + (baseRadius * 0.65f * cos(rad)).toFloat()
            val py = cy + (baseRadius * 0.65f * sin(rad)).toFloat()
            canvas.drawCircle(px, py, 6f, corePaint)
        }

        postInvalidateOnAnimation()
    }
}
