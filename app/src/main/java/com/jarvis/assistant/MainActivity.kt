package com.jarvis.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.*
import android.location.Location
import android.location.LocationManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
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
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private val BACKEND_URL = "https://jarvis-backend.kalkanerdem2021.workers.dev"

    private lateinit var prefs: SharedPreferences
    private lateinit var arcReactor: ArcReactorView
    private lateinit var statusText: TextView
    private lateinit var replyTextView: TextView
    private lateinit var leftDock: LinearLayout
    private lateinit var rightDock: LinearLayout

    // Kamera & El Takip (Uygulamaların arkasında çalışır)
    private lateinit var cameraTexture: TextureView
    private lateinit var handCursor: View
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var cameraOpen = false

    // El takip yumuşatma (EMA - titremeyi önler)
    private var smoothX = 0.5f
    private var smoothY = 0.5f
    private var lastSkinCount = 0
    private var lastHandActionTime = 0L
    private var selectedHandAppPkg: String? = null

    // Çift alkış algılama
    private var audioRecord: AudioRecord? = null
    @Volatile private var clapListening = false
    private var lastClapTime = 0L

    private var installedApps: List<AppEntry> = emptyList()
    private val recentBackgroundApps = mutableListOf<AppEntry>()

    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(45, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private var isSpeaking = false
    private var isProcessing = false
    private var isListening = false
    private var awaitingCommand = false

    data class AppEntry(val label: String, val packageName: String)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("jarvis_plugins", Context.MODE_PRIVATE)
        try {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } catch (_: Exception) {}

        installedApps = loadInstalledApps()
        selectedHandAppPkg = installedApps.firstOrNull()?.packageName

        setupUI()
        requestNeededPermissions()

        try {
            tts = TextToSpeech(this, this)
        } catch (_: Exception) {}
    }

    private fun loadInstalledApps(): List<AppEntry> {
        return try {
            val intent = Intent(Intent.ACTION_MAIN, null).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val list: List<ResolveInfo> = packageManager.queryIntentActivities(intent, 0)
            list.map {
                AppEntry(
                    label = it.loadLabel(packageManager).toString(),
                    packageName = it.activityInfo.packageName
                )
            }.distinctBy { it.packageName }
                .sortedBy { it.label.lowercase(Locale("tr", "TR")) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun requestNeededPermissions() {
        val needed = mutableListOf<String>()
        val perms = arrayOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.CAMERA,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.SEND_SMS
        )
        for (p in perms) {
            if (ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED) {
                needed.add(p)
            }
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
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startClapDetector()
            if (!cameraOpen) restartWakeWordListening(600)
        }
    }

    override fun onPause() {
        super.onPause()
        stopClapDetector()
        stopListening()
        stopCamera()
        try { tts?.stop() } catch (_: Exception) {}
    }

    private fun roundedBg(colorHex: String, radius: Float = 28f, strokeHex: String? = null): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(colorHex))
            cornerRadius = radius
            if (strokeHex != null) setStroke(2, Color.parseColor(strokeHex))
        }
    }

    private fun setupUI() {
        val rootFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#020814"))
        }

        // 1. KATMAN: Kamera önizlemesi (açıldığında arka planda yarı şeffaf durur, uygulamalar görünür kalır)
        cameraTexture = TextureView(this).apply {
            visibility = View.GONE
            alpha = 0.50f
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        rootFrame.addView(cameraTexture)

        // 2. KATMAN: Ana Sade Arayüz
        val mainLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // ÜST BAR
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(28, 44, 24, 16)
        }

        val title = TextView(this).apply {
            text = "J . A . R . V . I . S"
            textSize = 19f
            setTextColor(Color.parseColor("#00E5FF"))
            letterSpacing = 0.22f
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val camBtn = makeIconBtn("📷") { toggleCameraOverlay() }
        val settingsBtn = makeIconBtn("⚙") { showPluginsSettingsDialog() }
        val folderBtn = makeIconBtn("⊞") { showAllAppsFolderDialog() }

        topBar.addView(title)
        topBar.addView(camBtn)
        topBar.addView(settingsBtn)
        topBar.addView(folderBtn)

        // ORTA ALAN: Sol Uygulamalar | Ark Reaktörü | Sağ Uygulamalar
        val middleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }

        leftDock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(10, 16, 4, 16)
            layoutParams = LinearLayout.LayoutParams(92, LinearLayout.LayoutParams.MATCH_PARENT)
        }

        val centerCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }

        arcReactor = ArcReactorView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
            setOnClickListener { handleReactorTap() }
        }

        statusText = TextView(this).apply {
            text = "\"HEY JARVIS\" VEYA ÇİFT ALKIŞ"
            textSize = 13f
            setTextColor(Color.parseColor("#4FC3F7"))
            letterSpacing = 0.14f
            gravity = Gravity.CENTER
            typeface = Typeface.MONOSPACE
            setPadding(12, 8, 12, 12)
        }

        replyTextView = TextView(this).apply {
            text = ""
            textSize = 15f
            setTextColor(Color.parseColor("#E1F5FE"))
            gravity = Gravity.CENTER
            maxLines = 4
            setPadding(16, 4, 16, 20)
        }

        centerCol.addView(arcReactor)
        centerCol.addView(statusText)
        centerCol.addView(replyTextView)

        rightDock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(4, 16, 10, 16)
            layoutParams = LinearLayout.LayoutParams(92, LinearLayout.LayoutParams.MATCH_PARENT)
        }

        populateSideDocks()

        middleRow.addView(leftDock)
        middleRow.addView(centerCol)
        middleRow.addView(rightDock)

        // EN ALT İNCE ARKA PLAN YÖNETİMİ
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(16, 8, 16, 28)
        }

        val bgBtn = TextView(this).apply {
            text = "🗂 Arka Plan"
            textSize = 12f
            setTextColor(Color.parseColor("#90CAF9"))
            background = roundedBg("#220A192F", 24f, "#3300E5FF")
            setPadding(28, 12, 28, 12)
            setOnClickListener { showBackgroundManagerDialog() }
        }
        bottomBar.addView(bgBtn)

        mainLayout.addView(topBar)
        mainLayout.addView(middleRow)
        mainLayout.addView(bottomBar)
        rootFrame.addView(mainLayout)

        // 3. KATMAN: El Takip İmleci (Kamera açıkken görünür, tüm arayüzün üstünde akar)
        handCursor = View(this).apply {
            visibility = View.GONE
            background = roundedBg("#00E5FF", 30f, "#FFFFFF")
            layoutParams = FrameLayout.LayoutParams(36, 36)
        }
        rootFrame.addView(handCursor)

        setContentView(rootFrame)
    }

    private fun makeIconBtn(symbol: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = symbol
            textSize = 19f
            setTextColor(Color.parseColor("#B3E5FC"))
            gravity = Gravity.CENTER
            background = roundedBg("#330D2137", 20f, "#3300E5FF")
            layoutParams = LinearLayout.LayoutParams(66, 66).apply { leftMargin = 10 }
            setOnClickListener { onClick() }
        }
    }

    private fun populateSideDocks() {
        leftDock.removeAllViews()
        rightDock.removeAllViews()
        val dockApps = installedApps.take(10)
        dockApps.forEachIndexed { idx, app ->
            val shortName = app.label.take(3).uppercase(Locale("tr", "TR"))
            val btn = TextView(this).apply {
                text = shortName
                textSize = 11f
                setTextColor(Color.parseColor("#E1F5FE"))
                gravity = Gravity.CENTER
                background = roundedBg("#660D2137", 22f, "#4400E5FF")
                layoutParams = LinearLayout.LayoutParams(72, 72).apply { bottomMargin = 16 }
                setOnClickListener { launchApp(app) }
                setOnLongClickListener {
                    selectedHandAppPkg = app.packageName
                    Toast.makeText(this@MainActivity, "El takibi hedefi: ${app.label}", Toast.LENGTH_SHORT).show()
                    true
                }
            }
            if (idx % 2 == 0) leftDock.addView(btn) else rightDock.addView(btn)
        }
    }

    private fun launchApp(app: AppEntry) {
        try {
            val intent = packageManager.getLaunchIntentForPackage(app.packageName)
            if (intent != null) {
                if (recentBackgroundApps.none { it.packageName == app.packageName }) {
                    recentBackgroundApps.add(0, app)
                }
                startActivity(intent)
            }
        } catch (_: Exception) {
            Toast.makeText(this, "${app.label} açılamadı", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showAllAppsFolderDialog() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#081220"))
        }
        val grid = GridLayout(this).apply {
            columnCount = 3
            setPadding(20, 20, 20, 20)
        }

        for (app in installedApps) {
            val item = TextView(this).apply {
                text = app.label
                textSize = 12f
                maxLines = 2
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                background = roundedBg("#16263A", 18f, "#3300E5FF")
                setPadding(12, 24, 12, 24)
                layoutParams = GridLayout.LayoutParams().apply {
                    width = 0
                    columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                    setMargins(8, 8, 8, 8)
                }
                setOnClickListener { launchApp(app) }
            }
            grid.addView(item)
        }
        scroll.addView(grid)

        AlertDialog.Builder(this)
            .setTitle("Tüm Uygulamalar (${installedApps.size})")
            .setView(scroll)
            .setNegativeButton("Kapat", null)
            .show()
    }

    private fun showBackgroundManagerDialog() {
        if (recentBackgroundApps.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Arka Plan Yönetimi")
                .setMessage("Henüz açılan uygulama yok.")
                .setPositiveButton("Tamam", null)
                .show()
            return
        }
        val names = recentBackgroundApps.map { it.label }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Arka Plandaki Uygulamalar")
            .setItems(names) { _, which -> launchApp(recentBackgroundApps[which]) }
            .setNeutralButton("Temizle") { _, _ -> recentBackgroundApps.clear() }
            .setNegativeButton("Kapat", null)
            .show()
    }

    private fun showPluginsSettingsDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0A192F"))
            setPadding(40, 28, 40, 16)
        }
        fun addRow(label: String, key: String, def: Boolean): Switch {
            return Switch(this).apply {
                text = label
                textSize = 15f
                setTextColor(Color.WHITE)
                isChecked = prefs.getBoolean(key, def)
                setPadding(0, 14, 0, 14)
                container.addView(this)
            }
        }
        val gmailSw = addRow("📧 Gmail Eklentisi", "plugin_gmail", true)
        val waSw = addRow("💬 WhatsApp Eklentisi", "plugin_whatsapp", true)
        val calSw = addRow("📅 Takvim Eklentisi", "plugin_calendar", true)
        val conSw = addRow("👥 Rehber Eklentisi", "plugin_contacts", true)
        val smsSw = addRow("✉️ SMS Eklentisi", "plugin_sms", true)
        val camSw = addRow("📷 Kamera El Takibi", "plugin_camera", true)

        AlertDialog.Builder(this)
            .setTitle("JARVIS Ayarları")
            .setView(container)
            .setPositiveButton("Kaydet") { _, _ ->
                prefs.edit()
                    .putBoolean("plugin_gmail", gmailSw.isChecked)
                    .putBoolean("plugin_whatsapp", waSw.isChecked)
                    .putBoolean("plugin_calendar", calSw.isChecked)
                    .putBoolean("plugin_contacts", conSw.isChecked)
                    .putBoolean("plugin_sms", smsSw.isChecked)
                    .putBoolean("plugin_camera", camSw.isChecked)
                    .apply()
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    // --- ÇİFT ALKIŞ ALGILAYICI ---
    @SuppressLint("MissingPermission")
    private fun startClapDetector() {
        if (clapListening) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return

        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return

        try {
            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf
            )
            audioRecord?.startRecording()
            clapListening = true

            scope.launch(Dispatchers.IO) {
                val buf = ShortArray(minBuf)
                while (clapListening) {
                    if (isSpeaking || isProcessing || isListening) {
                        delay(150)
                        continue
                    }
                    val read = audioRecord?.read(buf, 0, buf.size) ?: 0
                    if (read > 0) {
                        var maxAmp = 0
                        for (i in 0 until read) {
                            val a = abs(buf[i].toInt())
                            if (a > maxAmp) maxAmp = a
                        }
                        if (maxAmp > 23000) {
                            val now = System.currentTimeMillis()
                            if (now - lastClapTime in 250L..900L) {
                                lastClapTime = 0L
                                withContext(Dispatchers.Main) {
                                    stopClapDetector()
                                    wakeUpAndListen()
                                }
                            } else {
                                lastClapTime = now
                            }
                            delay(180)
                        }
                    }
                }
            }
        } catch (_: Exception) {
            clapListening = false
        }
    }

    private fun stopClapDetector() {
        clapListening = false
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {}
        audioRecord = null
    }

    // --- KAMERA & YUMUŞATILMIŞ EL TAKİBİ ---
    private fun toggleCameraOverlay() {
        if (!prefs.getBoolean("plugin_camera", true)) {
            Toast.makeText(this, "Kamera eklentisi ayarlardan kapalı.", Toast.LENGTH_SHORT).show()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestNeededPermissions()
            return
        }
        if (cameraOpen) {
            stopCamera()
            cameraTexture.visibility = View.GONE
            handCursor.visibility = View.GONE
            statusText.text = "\"HEY JARVIS\" VEYA ÇİFT ALKIŞ"
        } else {
            cameraTexture.visibility = View.VISIBLE
            handCursor.visibility = View.VISIBLE
            statusText.text = "EL TAKİBİ AKTİF (AÇ: UYGULAMA / KAPAT: ARKA PLAN)"
            startCamera()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startCamera() {
        if (!cameraTexture.isAvailable) {
            cameraTexture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, w: Int, h: Int) = startCamera()
                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) {}
                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture) = true
                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = processHandTrackingFrame()
            }
            return
        }
        cameraTexture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = processHandTrackingFrame()
        }

        try {
            val mgr = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val frontId = mgr.cameraIdList.firstOrNull {
                mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            } ?: mgr.cameraIdList.first()

            mgr.openCamera(frontId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    cameraOpen = true
                    val surface = Surface(cameraTexture.surfaceTexture)
                    val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(surface)
                    }
                    camera.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            captureSession = session
                            session.setRepeatingRequest(req.build(), null, mainHandler)
                        }
                        override fun onConfigureFailed(session: CameraCaptureSession) {}
                    }, mainHandler)
                }
                override fun onDisconnected(camera: CameraDevice) { stopCamera() }
                override fun onError(camera: CameraDevice, error: Int) { stopCamera() }
            }, mainHandler)
        } catch (_: Exception) {}
    }

    private fun processHandTrackingFrame() {
        val bmp = cameraTexture.getBitmap(64, 64) ?: return
        var sumX = 0L
        var sumY = 0L
        var count = 0

        for (y in 0 until 64 step 2) {
            for (x in 0 until 64 step 2) {
                val p = bmp.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                if (r > 95 && g > 40 && b > 20 && r > g && r > b && abs(r - g) > 15) {
                    sumX += (64 - x) // Ön kamera ayna düzeltmesi
                    sumY += y
                    count++
                }
            }
        }
        bmp.recycle()

        if (count > 18) {
            val targetX = (sumX.toFloat() / count) / 64f
            val targetY = (sumY.toFloat() / count) / 64f

            // EMA yumuşatma filtresi: titremeyi ve takılmayı azaltır
            val alpha = 0.25f
            smoothX += (targetX - smoothX) * alpha
            smoothY += (targetY - smoothY) * alpha

            val parentW = (handCursor.parent as? View)?.width ?: resources.displayMetrics.widthPixels
            val parentH = (handCursor.parent as? View)?.height ?: resources.displayMetrics.heightPixels

            handCursor.x = (smoothX * parentW - 18).coerceIn(0f, (parentW - 36).toFloat())
            handCursor.y = (smoothY * parentH - 18).coerceIn(0f, (parentH - 36).toFloat())
        }

        val now = System.currentTimeMillis()
        if (lastSkinCount > 0 && now - lastHandActionTime > 2500L) {
            val delta = count - lastSkinCount
            if (delta > 160) {
                lastHandActionTime = now
                val app = installedApps.firstOrNull { it.packageName == selectedHandAppPkg }
                if (app != null) launchApp(app)
            } else if (delta < -160) {
                lastHandActionTime = now
                moveTaskToBack(true)
            }
        }
        lastSkinCount = count
    }

    private fun stopCamera() {
        cameraOpen = false
        try { captureSession?.close() } catch (_: Exception) {}
        try { cameraDevice?.close() } catch (_: Exception) {}
        captureSession = null
        cameraDevice = null
    }

    // --- SES & KOMUT ---
    private fun handleReactorTap() {
        if (isProcessing) return
        if (isSpeaking) try { tts?.stop() } catch (_: Exception) {}
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestNeededPermissions()
            return
        }
        stopClapDetector()
        wakeUpAndListen()
    }

    private fun wakeUpAndListen() {
        awaitingCommand = true
        statusText.text = "DİNLİYORUM..."
        arcReactor.setState(ArcReactorView.State.LISTENING)
        startFreshListening()
    }

    private fun stopListening() {
        isListening = false
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
            speechRecognizer = null
        } catch (_: Exception) {}
    }

    private fun restartWakeWordListening(delayMs: Long = 500) {
        mainHandler.postDelayed({
            if (!isSpeaking && !isProcessing && !isFinishing && !isDestroyed) {
                startClapDetector()
                startFreshListening()
            }
        }, delayMs)
    }

    private fun startFreshListening() {
        if (isSpeaking || isProcessing) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        stopListening()
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return

        try {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
            speechRecognizer?.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) { isListening = true }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {
                    if (awaitingCommand) arcReactor.setAudioLevel(rmsdB)
                }
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error: Int) {
                    stopListening()
                    if (!isSpeaking && !isProcessing) {
                        awaitingCommand = false
                        statusText.text = "\"HEY JARVIS\" VEYA ÇİFT ALKIŞ"
                        arcReactor.setState(ArcReactorView.State.IDLE)
                        restartWakeWordListening(700)
                    }
                }
                override fun onResults(results: Bundle?) {
                    stopListening()
                    val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim() ?: ""
                    handleSpokenText(spoken)
                }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "tr-TR")
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            speechRecognizer?.startListening(intent)
        } catch (_: Exception) {
            stopListening()
            restartWakeWordListening(1200)
        }
    }

    private fun handleSpokenText(spoken: String) {
        if (spoken.isBlank()) {
            awaitingCommand = false
            statusText.text = "\"HEY JARVIS\" VEYA ÇİFT ALKIŞ"
            arcReactor.setState(ArcReactorView.State.IDLE)
            restartWakeWordListening(400)
            return
        }
        val lower = spoken.lowercase(Locale("tr", "TR"))
        val wake = lower.contains("hey jarvis") || lower.contains("jarvis") || lower.contains("carvis") || lower.contains("çarvis")
        val cmd = if (wake) lower
            .replace("hey jarvis", "")
            .replace("jarvis", "")
            .replace("carvis", "")
            .replace("çarvis", "")
            .trim()
        else if (awaitingCommand) spoken
        else { restartWakeWordListening(400); return }

        if (cmd.isEmpty()) {
            awaitingCommand = true
            speakText("Buyurun efendim, sizi dinliyorum.")
            return
        }
        awaitingCommand = false
        askBackend(cmd)
    }

    private fun tryHandleLocalPluginAction(command: String, replyText: String) {
        val lower = command.lowercase(Locale("tr", "TR"))
        if ((lower.contains("whatsapp") || lower.contains("mesaj gönder") || lower.contains("mesaj at")) &&
            prefs.getBoolean("plugin_whatsapp", true)
        ) {
            try {
                startActivity(Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    setPackage("com.whatsapp")
                    putExtra(Intent.EXTRA_TEXT, replyText)
                })
            } catch (_: Exception) {}
        } else if ((lower.contains("mail at") || lower.contains("e-posta") || lower.contains("gmail")) &&
            prefs.getBoolean("plugin_gmail", true)
        ) {
            try {
                startActivity(Intent(Intent.ACTION_SENDTO).apply {
                    data = Uri.parse("mailto:")
                    putExtra(Intent.EXTRA_SUBJECT, "JARVIS Notu")
                    putExtra(Intent.EXTRA_TEXT, replyText)
                })
            } catch (_: Exception) {}
        } else if ((lower.contains("sms")) && prefs.getBoolean("plugin_sms", true)) {
            try {
                startActivity(Intent(Intent.ACTION_SENDTO).apply {
                    data = Uri.parse("smsto:")
                    putExtra("sms_body", replyText)
                })
            } catch (_: Exception) {}
        } else if ((lower.contains("rehber") || lower.contains("kişiler")) && prefs.getBoolean("plugin_contacts", true)) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, ContactsContract.Contacts.CONTENT_URI))
            } catch (_: Exception) {}
        } else if ((lower.contains("takvim") || lower.contains("etkinlik")) && prefs.getBoolean("plugin_calendar", true)) {
            try {
                startActivity(Intent(Intent.ACTION_INSERT).apply {
                    data = CalendarContract.Events.CONTENT_URI
                    putExtra(CalendarContract.Events.TITLE, command)
                    putExtra(CalendarContract.Events.DESCRIPTION, replyText)
                })
            } catch (_: Exception) {}
        } else if (lower.contains("kamera") || lower.contains("el takip")) {
            toggleCameraOverlay()
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            try {
                tts?.language = Locale("tr", "TR")
                tts?.setPitch(0.95f)
                tts?.setSpeechRate(1.05f)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {
                        isSpeaking = true
                        mainHandler.post {
                            statusText.text = "KONUŞUYOR..."
                            arcReactor.setState(ArcReactorView.State.SPEAKING)
                        }
                    }
                    override fun onDone(id: String?) {
                        isSpeaking = false
                        mainHandler.post {
                            statusText.text = "\"HEY JARVIS\" VEYA ÇİFT ALKIŞ"
                            arcReactor.setState(ArcReactorView.State.IDLE)
                            restartWakeWordListening(300)
                        }
                    }
                    @Deprecated("Deprecated")
                    override fun onError(id: String?) {
                        isSpeaking = false
                        mainHandler.post {
                            statusText.text = "\"HEY JARVIS\" VEYA ÇİFT ALKIŞ"
                            arcReactor.setState(ArcReactorView.State.IDLE)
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
        stopClapDetector()
        statusText.text = "DÜŞÜNÜYOR..."
        arcReactor.setState(ArcReactorView.State.THINKING)
        val loc = getLastLocation()

        scope.launch {
            var replyText = "Yanıt alınamadı efendim."
            withContext(Dispatchers.IO) {
                try {
                    val pluginsJson = JSONObject()
                        .put("gmail", prefs.getBoolean("plugin_gmail", true))
                        .put("whatsapp", prefs.getBoolean("plugin_whatsapp", true))
                        .put("calendar", prefs.getBoolean("plugin_calendar", true))
                        .put("contacts", prefs.getBoolean("plugin_contacts", true))
                        .put("sms", prefs.getBoolean("plugin_sms", true))
                        .put("camera", prefs.getBoolean("plugin_camera", true))

                    val reqJson = JSONObject()
                        .put("prompt", command)
                        .put("plugins", pluginsJson)
                    if (loc != null) {
                        reqJson.put("lat", loc.latitude)
                        reqJson.put("lon", loc.longitude)
                    }
                    val body = reqJson.toString().toRequestBody("application/json".toMediaType())
                    val req = Request.Builder().url(BACKEND_URL).post(body).build()
                    httpClient.newCall(req).execute().use { res ->
                        val resJson = JSONObject(res.body?.string() ?: "{}")
                        replyText = resJson.optString("reply", "Yanıt alınamadı efendim.")
                    }
                } catch (e: Exception) {
                    replyText = "Sunucu hatası: ${e.message}"
                }
            }
            isProcessing = false
            replyTextView.text = replyText
            speakText(replyText)
            tryHandleLocalPluginAction(command, replyText)
        }
    }

    private fun speakText(text: String) {
        try {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), "JARVIS_REPLY")
        } catch (_: Exception) {
            isSpeaking = false
            statusText.text = "\"HEY JARVIS\" VEYA ÇİFT ALKIŞ"
            arcReactor.setState(ArcReactorView.State.IDLE)
            restartWakeWordListening(500)
        }
    }

    override fun onDestroy() {
        scope.cancel()
        stopClapDetector()
        stopListening()
        stopCamera()
        try { tts?.shutdown() } catch (_: Exception) {}
        super.onDestroy()
    }
}

class ArcReactorView(context: Context) : View(context) {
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

    fun setState(newState: State) { state = newState }
    fun setAudioLevel(rms: Float) { audioLevel = rms.coerceIn(0f, 12f) }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val baseRadius = (minOf(width, height) * 0.36f) + (audioLevel * 4f)

        val speed = when (state) {
            State.IDLE -> 0.8f
            State.LISTENING -> 2.4f
            State.THINKING -> 5.0f
            State.SPEAKING -> 3.2f
        }
        angle = (angle + speed) % 360f

        val primaryColor = when (state) {
            State.IDLE -> Color.parseColor("#00B0FF")
            State.LISTENING -> Color.parseColor("#00E5FF")
            State.THINKING -> Color.parseColor("#2979FF")
            State.SPEAKING -> Color.parseColor("#80D8FF")
        }

        corePaint.shader = RadialGradient(
            cx, cy, baseRadius * 1.45f,
            intArrayOf(Color.argb(130, 0, 229, 255), Color.TRANSPARENT),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, baseRadius * 1.45f, corePaint)

        ringPaint.color = primaryColor
        ringPaint.strokeWidth = 7f
        val outerRect = RectF(cx - baseRadius * 1.15f, cy - baseRadius * 1.15f, cx + baseRadius * 1.15f, cy + baseRadius * 1.15f)
        for (i in 0 until 4) {
            canvas.drawArc(outerRect, angle + i * 90f, 55f, false, ringPaint)
        }

        ringPaint.strokeWidth = 4f
        ringPaint.alpha = 185
        val midRect = RectF(cx - baseRadius * 0.85f, cy - baseRadius * 0.85f, cx + baseRadius * 0.85f, cy + baseRadius * 0.85f)
        for (i in 0 until 6) {
            canvas.drawArc(midRect, -angle * 1.4f + i * 60f, 35f, false, ringPaint)
        }

        ringPaint.alpha = 255
        ringPaint.strokeWidth = 9f
        canvas.drawCircle(cx, cy, baseRadius * 0.42f, ringPaint)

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
