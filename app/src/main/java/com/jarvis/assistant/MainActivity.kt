package com.jarvis.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.*
import android.location.Location
import android.location.LocationManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.*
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

    private lateinit var prefs: SharedPreferences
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
        prefs = getSharedPreferences("jarvis_plugins", Context.MODE_PRIVATE)
        try {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } catch (_: Exception) {}

        setupUI()
        requestNeededPermissions()

        try {
            tts = TextToSpeech(this, this)
        } catch (_: Exception) {}
    }

    private fun requestNeededPermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 100)
        }
    }

    @SuppressLint("MissingPermission")
    private fun getLastLocation(): Location? {
        val hasFine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) return null
        return try {
            val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val gps = if (hasFine) lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) else null
            val net = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            gps ?: net
        } catch (_: Exception) {
            null
        }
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
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.parseColor("#020814"))
            setPadding(40, 64, 40, 64)
        }

        val topBar = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val title = TextView(this).apply {
            text = "J . A . R . V . I . S"
            textSize = 28f
            setTextColor(Color.parseColor("#00E5FF"))
            letterSpacing = 0.25f
            gravity = Gravity.CENTER
            typeface = Typeface.MONOSPACE
        }

        val settingsBtn = TextView(this).apply {
            text = "⚙"
            textSize = 28f
            setTextColor(Color.parseColor("#00E5FF"))
            setPadding(24, 8, 24, 8)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.CENTER_VERTICAL
            )
            setOnClickListener { showPluginsSettingsDialog() }
        }

        topBar.addView(title)
        topBar.addView(settingsBtn)

        val hologramContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        hologramView = HologramView(this).apply {
            setOnClickListener { handleTap() }
        }
        hologramContainer.addView(hologramView)

        statusText = TextView(this).apply {
            text = "\"JARVIS\" DEYİN VEYA DOKUNUN"
            textSize = 17f
            setTextColor(Color.parseColor("#4FC3F7"))
            letterSpacing = 0.12f
            gravity = Gravity.CENTER
            typeface = Typeface.MONOSPACE
            setPadding(0, 24, 0, 18)
        }

        transcriptText = TextView(this).apply {
            text = "Sistem çevrimiçi."
            textSize = 18f
            setTextColor(Color.parseColor("#B3E5FC"))
            gravity = Gravity.CENTER
            minLines = 3
            setPadding(16, 12, 16, 28)
        }

        root.addView(topBar)
        root.addView(hologramContainer)
        root.addView(statusText)
        root.addView(transcriptText)
        setContentView(root)
    }

    private fun showPluginsSettingsDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#061326"))
            setPadding(48, 36, 48, 24)
        }

        fun addPluginRow(label: String, key: String, defaultVal: Boolean): Switch {
            val sw = Switch(this).apply {
                text = label
                textSize = 16f
                setTextColor(Color.parseColor("#E1F5FE"))
                isChecked = prefs.getBoolean(key, defaultVal)
                setPadding(0, 20, 0, 20)
            }
            container.addView(sw)
            return sw
        }

        val gmailSwitch = addPluginRow("📧 Gmail Eklentisi", "plugin_gmail", true)
        val gmailInput = EditText(this).apply {
            hint = "Gmail adresiniz (isteğe bağlı)"
            setHintTextColor(Color.parseColor("#607D8B"))
            setTextColor(Color.WHITE)
            setText(prefs.getString("gmail_address", ""))
        }
        container.addView(gmailInput)

        val whatsappSwitch = addPluginRow("💬 WhatsApp Eklentisi", "plugin_whatsapp", true)
        val calendarSwitch = addPluginRow("📅 Takvim Eklentisi", "plugin_calendar", true)

        AlertDialog.Builder(this)
            .setTitle("JARVIS Eklenti Ayarları")
            .setView(container)
            .setPositiveButton("Kaydet") { _, _ ->
                prefs.edit()
                    .putBoolean("plugin_gmail", gmailSwitch.isChecked)
                    .putString("gmail_address", gmailInput.text.toString().trim())
                    .putBoolean("plugin_whatsapp", whatsappSwitch.isChecked)
                    .putBoolean("plugin_calendar", calendarSwitch.isChecked)
                    .apply()
                Toast.makeText(this, "Eklenti ayarları kaydedildi", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun tryHandleLocalPluginAction(command: String): Boolean {
        val lower = command.lowercase(Locale("tr", "TR"))

        if ((lower.contains("whatsapp") || lower.contains("mesaj gönder") || lower.contains("mesaj at")) &&
            prefs.getBoolean("plugin_whatsapp", true)
        ) {
            try {
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    setPackage("com.whatsapp")
                    putExtra(Intent.EXTRA_TEXT, command)
                }
                startActivity(intent)
                speakWithFallbackTTS("WhatsApp'ı açıyorum efendim.")
                return true
            } catch (_: Exception) {
                speakWithFallbackTTS("WhatsApp uygulaması bulunamadı efendim.")
                return true
            }
        }

        if ((lower.contains("mail at") || lower.contains("e-posta") || lower.contains("eposta") || lower.contains("gmail")) &&
            prefs.getBoolean("plugin_gmail", true)
        ) {
            try {
                val savedMail = prefs.getString("gmail_address", "") ?: ""
                val intent = Intent(Intent.ACTION_SENDTO).apply {
                    data = Uri.parse("mailto:$savedMail")
                    putExtra(Intent.EXTRA_SUBJECT, "JARVIS Notu")
                    putExtra(Intent.EXTRA_TEXT, command)
                }
                startActivity(intent)
                speakWithFallbackTTS("E-posta ekranını açıyorum efendim.")
                return true
            } catch (_: Exception) {}
        }

        if ((lower.contains("takvim") || lower.contains("etkinlik ekle") || lower.contains("hatırlatıcı ekle")) &&
            prefs.getBoolean("plugin_calendar", true)
        ) {
            try {
                val intent = Intent(Intent.ACTION_INSERT).apply {
                    data = CalendarContract.Events.CONTENT_URI
                    putExtra(CalendarContract.Events.TITLE, command)
                }
                startActivity(intent)
                speakWithFallbackTTS("Takvimi açıyorum efendim.")
                return true
            } catch (_: Exception) {}
        }

        return false
    }

    private fun handleTap() {
        if (isProcessing) return
        if (isSpeaking) stopAllAudio()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestNeededPermissions()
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
        try { tts?.stop() } catch (_: Exception) {}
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
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return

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
                    if (awaitingCommand) hologramView.setAudioLevel(rmsdB)
                }

                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    if (awaitingCommand) statusText.text = "İŞLENİYOR..."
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
                    handleSpokenText(matches?.firstOrNull()?.trim() ?: "")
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

        val finalCmd = if (wakeDetected) {
            lower.replace("jarvis", "").replace("carvis", "").replace("çarvis", "").trim()
        } else if (awaitingCommand) {
            spoken
        } else {
            restartWakeWordListening(400)
            return
        }

        if (finalCmd.isEmpty()) {
            awaitingCommand = true
            speakWithFallbackTTS("Buyurun efendim, sizi dinliyorum.")
            return
        }

        awaitingCommand = false
        if (!tryHandleLocalPluginAction(finalCmd)) {
            askBackend(finalCmd)
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            try {
                tts?.language = Locale("tr", "TR")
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

        val loc = getLastLocation()

        scope.launch {
            var replyText = "Yanıt alınamadı efendim."
            var audioBase64: String? = null

            withContext(Dispatchers.IO) {
                try {
                    val pluginsJson = JSONObject()
                        .put("gmail", prefs.getBoolean("plugin_gmail", true))
                        .put("whatsapp", prefs.getBoolean("plugin_whatsapp", true))
                        .put("calendar", prefs.getBoolean("plugin_calendar", true))

                    val reqJson = JSONObject()
                        .put("prompt", command)
                        .put("plugins", pluginsJson)

                    if (loc != null) {
                        reqJson.put("lat", loc.latitude)
                        reqJson.put("lon", loc.longitude)
                    }

                    val body = reqJson.toString().toRequestBody("application/json".toMediaType())
                    val request = Request.Builder().url(BACKEND_URL).post(body).build()
                    httpClient.newCall(request).execute().use { response ->
                        val resBody = response.body?.string() ?: "{}"
                        val resJson = JSONObject(resBody)
                        replyText = resJson.optString("reply", "Yanıt alınamadı efendim.")
                        val audioVal = resJson.optString("audio", "")
                        if (audioVal.isNotBlank()) audioBase64 = audioVal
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
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), "JARVIS_REPLY")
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
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            restartWakeWordListening(300)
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

    fun setActiveState(newState: State) { state = newState }
    fun setAudioLevel(rms: Float) { audioLevel = rms.coerceIn(0f, 12f) }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val baseRadius = (minOf(width, height) * 0.34f) + (audioLevel * 5f)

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
        ringPaint.strokeWidth = 7f
        val outerRect = RectF(cx - baseRadius * 1.15f, cy - baseRadius * 1.15f, cx + baseRadius * 1.15f, cy + baseRadius * 1.15f)
        for (i in 0 until 4) {
            canvas.drawArc(outerRect, angle + i * 90f, 55f, false, ringPaint)
        }

        ringPaint.strokeWidth = 4f
        ringPaint.alpha = 180
        val midRect = RectF(cx - baseRadius * 0.85f, cy - baseRadius * 0.85f, cx + baseRadius * 0.85f, cy + baseRadius * 0.85f)
        for (i in 0 until 6) {
            canvas.drawArc(midRect, -angle * 1.4f + i * 60f, 35f, false, ringPaint)
        }

        ringPaint.alpha = 255
        ringPaint.strokeWidth = 9f
        canvas.drawCircle(cx, cy, baseRadius * 0.45f, ringPaint)

        corePaint.shader = null
        corePaint.color = primaryColor
        for (i in 0 until 8) {
            val rad = Math.toRadians((angle * 1.2 + i * 45).toDouble())
            val px = cx + (baseRadius * 0.65f * cos(rad)).toFloat()
            val py = cy + (baseRadius * 0.65f * sin(rad)).toFloat()
            canvas.drawCircle(px, py, 7f, corePaint)
        }

        postInvalidateOnAnimation()
    }
}
