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

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private val BACKEND_URL = "https://jarvis-backend.kalkanerdem2021.workers.dev"

    private lateinit var prefs: SharedPreferences
    private lateinit var chatContainer: LinearLayout
    private lateinit var chatScroll: ScrollView
    private lateinit var inputField: EditText
    private lateinit var statusBadge: TextView
    private lateinit var micBtn: TextView
    private lateinit var leftDock: LinearLayout
    private lateinit var rightDock: LinearLayout

    // Kamera & El Takip bileşenleri
    private lateinit var cameraOverlay: FrameLayout
    private lateinit var cameraTexture: TextureView
    private lateinit var handCursor: View
    private lateinit var handStatusText: TextView
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var cameraOpen = false
    private var lastFrameBrightness = 0
    private var lastHandActionTime = 0L
    private var selectedHandAppPkg: String? = null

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

        addChatBubble("Merhaba! Ben JARVIS. Sorunu yazabilir, \"Jarvis\" deyip konuşabilir, sağ/soldaki uygulamalara dokunabilir veya kamerayla el takibini açabilirsin.", false)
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
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED && !cameraOpen) {
            restartWakeWordListening(600)
        }
    }

    override fun onPause() {
        super.onPause()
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
            setBackgroundColor(Color.parseColor("#0D1117"))
        }

        val mainLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // ÜST BAR (Geniş & ChatGPT tarzı + Kamera + Ayarlar + Sağ en üstte Tüm Uygulamalar Klasörü)
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#161B22"))
            setPadding(24, 36, 20, 20)
        }

        val title = TextView(this).apply {
            text = "JARVIS"
            textSize = 22f
            setTextColor(Color.parseColor("#58A6FF"))
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        statusBadge = TextView(this).apply {
            text = "Hazır"
            textSize = 12f
            setTextColor(Color.parseColor("#7EE787"))
            background = roundedBg("#1F2937", 20f)
            setPadding(18, 8, 18, 8)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = 12 }
        }

        val camBtn = makeIconBtn("📷") { toggleCameraOverlay() }
        val settingsBtn = makeIconBtn("⚙") { showPluginsSettingsDialog() }
        val folderBtn = makeIconBtn("⊞") { showAllAppsFolderDialog() }

        topBar.addView(title)
        topBar.addView(statusBadge)
        topBar.addView(camBtn)
        topBar.addView(settingsBtn)
        topBar.addView(folderBtn)

        // ORTA ALAN: Sol Uygulamalar | Geniş ChatGPT Sohbet Alanı | Sağ Uygulamalar
        val middleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }

        leftDock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL or Gravity.TOP
            setBackgroundColor(Color.parseColor("#11161D"))
            setPadding(6, 16, 6, 16)
            layoutParams = LinearLayout.LayoutParams(96, LinearLayout.LayoutParams.MATCH_PARENT)
        }

        chatScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            setPadding(16, 16, 16, 16)
        }
        chatContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }
        chatScroll.addView(chatContainer)

        rightDock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL or Gravity.TOP
            setBackgroundColor(Color.parseColor("#11161D"))
            setPadding(6, 16, 6, 16)
            layoutParams = LinearLayout.LayoutParams(96, LinearLayout.LayoutParams.MATCH_PARENT)
        }

        populateSideDocks()

        middleRow.addView(leftDock)
        middleRow.addView(chatScroll)
        middleRow.addView(rightDock)

        // YAZI / SES GİRİŞ ÇUBUĞU
        val inputBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#161B22"))
            setPadding(16, 14, 16, 14)
        }

        inputField = EditText(this).apply {
            hint = "JARVIS'e bir şey sor..."
            setHintTextColor(Color.parseColor("#8B949E"))
            setTextColor(Color.WHITE)
            textSize = 15f
            background = roundedBg("#21262D", 28f, "#30363D")
            setPadding(28, 18, 28, 18)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = 10
            }
        }

        micBtn = TextView(this).apply {
            text = "🎤"
            textSize = 20f
            gravity = Gravity.CENTER
            background = roundedBg("#1F6FEB", 40f)
            layoutParams = LinearLayout.LayoutParams(76, 76).apply { rightMargin = 8 }
            setOnClickListener { handleMicTap() }
        }

        val sendBtn = TextView(this).apply {
            text = "➤"
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = roundedBg("#238636", 40f)
            layoutParams = LinearLayout.LayoutParams(76, 76)
            setOnClickListener {
                val txt = inputField.text.toString().trim()
                if (txt.isNotEmpty()) {
                    inputField.setText("")
                    addChatBubble(txt, true)
                    askBackend(txt)
                }
            }
        }

        inputBar.addView(inputField)
        inputBar.addView(micBtn)
        inputBar.addView(sendBtn)

        // EN ALT ARKA PLAN YÖNETİMİ ÇUBUĞU
        val bottomBgBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#0A0D12"))
            setPadding(16, 10, 16, 14)
        }

        val bgManageBtn = TextView(this).apply {
            text = "🗂 Arka Plan Yönetimi"
            textSize = 13f
            setTextColor(Color.parseColor("#C9D1D9"))
            background = roundedBg("#21262D", 20f)
            setPadding(28, 12, 28, 12)
            setOnClickListener { showBackgroundManagerDialog() }
        }

        val homeBtn = TextView(this).apply {
            text = "⌂ Ana Ekran"
            textSize = 13f
            setTextColor(Color.parseColor("#C9D1D9"))
            background = roundedBg("#21262D", 20f)
            setPadding(28, 12, 28, 12)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = 16 }
            setOnClickListener {
                val home = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                startActivity(home)
            }
        }

        bottomBgBar.addView(bgManageBtn)
        bottomBgBar.addView(homeBtn)

        mainLayout.addView(topBar)
        mainLayout.addView(middleRow)
        mainLayout.addView(inputBar)
        mainLayout.addView(bottomBgBar)

        // KAMERA EL TAKİP KATMANI (Üstte açılır/kapanır)
        cameraOverlay = FrameLayout(this).apply {
            visibility = View.GONE
            setBackgroundColor(Color.BLACK)
        }
        cameraTexture = TextureView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        handCursor = View(this).apply {
            background = roundedBg("#00E5FF", 30f, "#FFFFFF")
            layoutParams = FrameLayout.LayoutParams(44, 44)
        }
        handStatusText = TextView(this).apply {
            text = "El Takibi Aktif • Aç: Uygulama Aç / Kapat: Ana Ekran"
            textSize = 14f
            setTextColor(Color.WHITE)
            background = roundedBg("#88000000", 16f)
            setPadding(24, 14, 24, 14)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = 48 }
        }
        val closeCamBtn = TextView(this).apply {
            text = "✕ Kapat"
            textSize = 15f
            setTextColor(Color.WHITE)
            background = roundedBg("#CCDA3633", 24f)
            setPadding(32, 16, 32, 16)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = 64 }
            setOnClickListener { toggleCameraOverlay() }
        }

        cameraOverlay.addView(cameraTexture)
        cameraOverlay.addView(handCursor)
        cameraOverlay.addView(handStatusText)
        cameraOverlay.addView(closeCamBtn)

        rootFrame.addView(mainLayout)
        rootFrame.addView(cameraOverlay)
        setContentView(rootFrame)
    }

    private fun makeIconBtn(symbol: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = symbol
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = roundedBg("#21262D", 18f)
            layoutParams = LinearLayout.LayoutParams(68, 68).apply { leftMargin = 8 }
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
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = roundedBg("#1F2937", 20f, "#30363D")
                layoutParams = LinearLayout.LayoutParams(76, 76).apply { bottomMargin = 14 }
                setOnClickListener { launchApp(app) }
                setOnLongClickListener {
                    selectedHandAppPkg = app.packageName
                    Toast.makeText(this@MainActivity, "El takibi uygulaması: ${app.label}", Toast.LENGTH_SHORT).show()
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
            setBackgroundColor(Color.parseColor("#0D1117"))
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
                background = roundedBg("#1F2937", 18f, "#30363D")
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
                .setMessage("Henüz JARVIS üzerinden açılan bir uygulama yok.")
                .setPositiveButton("Tamam", null)
                .show()
            return
        }
        val names = recentBackgroundApps.map { it.label }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Arka Plandaki Uygulamalar")
            .setItems(names) { _, which ->
                launchApp(recentBackgroundApps[which])
            }
            .setNeutralButton("Listeyi Temizle") { _, _ ->
                recentBackgroundApps.clear()
                Toast.makeText(this, "Arka plan listesi temizlendi", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Kapat", null)
            .show()
    }

    private fun addChatBubble(text: String, isUser: Boolean) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (isUser) Gravity.END else Gravity.START
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 14 }
        }
        val bubble = TextView(this).apply {
            this.text = text
            textSize = 15f
            setTextColor(Color.WHITE)
            background = roundedBg(if (isUser) "#1F6FEB" else "#21262D", 22f)
            setPadding(24, 16, 24, 16)
            maxWidth = (resources.displayMetrics.widthPixels * 0.62).toInt()
        }
        row.addView(bubble)
        chatContainer.addView(row)
        chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun showPluginsSettingsDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#161B22"))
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
        val gmailInput = EditText(this).apply {
            hint = "Gmail adresiniz (isteğe bağlı)"
            setHintTextColor(Color.parseColor("#8B949E"))
            setTextColor(Color.WHITE)
            setText(prefs.getString("gmail_address", ""))
        }
        container.addView(gmailInput)
        val waSw = addRow("💬 WhatsApp Eklentisi", "plugin_whatsapp", true)
        val calSw = addRow("📅 Takvim Eklentisi", "plugin_calendar", true)
        val conSw = addRow("👥 Rehber Eklentisi", "plugin_contacts", true)
        val smsSw = addRow("✉️ SMS Eklentisi", "plugin_sms", true)
        val camSw = addRow("📷 Kamera El Takibi", "plugin_camera", true)

        AlertDialog.Builder(this)
            .setTitle("JARVIS Eklenti Ayarları")
            .setView(container)
            .setPositiveButton("Kaydet") { _, _ ->
                prefs.edit()
                    .putBoolean("plugin_gmail", gmailSw.isChecked)
                    .putString("gmail_address", gmailInput.text.toString().trim())
                    .putBoolean("plugin_whatsapp", waSw.isChecked)
                    .putBoolean("plugin_calendar", calSw.isChecked)
                    .putBoolean("plugin_contacts", conSw.isChecked)
                    .putBoolean("plugin_sms", smsSw.isChecked)
                    .putBoolean("plugin_camera", camSw.isChecked)
                    .apply()
                Toast.makeText(this, "Eklentiler kaydedildi", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    // --- KAMERA & EL TAKİP ---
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
            cameraOverlay.visibility = View.GONE
            restartWakeWordListening(400)
        } else {
            stopListening()
            cameraOverlay.visibility = View.VISIBLE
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
        var count = 0L
        var brightnessSum = 0L

        for (y in 0 until 64 step 2) {
            for (x in 0 until 64 step 2) {
                val p = bmp.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                brightnessSum += (r + g + b)
                // Cilt rengi / el bölgesi filtresi
                if (r > 95 && g > 40 && b > 20 && r > g && r > b && abs(r - g) > 15) {
                    sumX += (64 - x) // Ön kamera ayna düzeltmesi
                    sumY += y
                    count++
                }
            }
        }
        bmp.recycle()

        if (count > 20) {
            val avgX = (sumX / count).toFloat() / 64f
            val avgY = (sumY / count).toFloat() / 64f
            handCursor.x = avgX * cameraOverlay.width - 22
            handCursor.y = avgY * cameraOverlay.height - 22
        }

        val avgBrightness = (brightnessSum / (32 * 32)).toInt()
        val now = System.currentTimeMillis()
        if (lastFrameBrightness > 0 && now - lastHandActionTime > 2500L) {
            val delta = count.toInt() - lastFrameBrightness
            if (delta > 180) {
                // El dışa doğru açıldı -> seçili uygulamayı aç
                lastHandActionTime = now
                handStatusText.text = "El açıldı → Uygulama açılıyor"
                val pkg = selectedHandAppPkg
                val app = installedApps.firstOrNull { it.packageName == pkg }
                if (app != null) {
                    stopCamera()
                    cameraOverlay.visibility = View.GONE
                    launchApp(app)
                }
            } else if (delta < -180) {
                // El kapandı -> arka plana al
                lastHandActionTime = now
                handStatusText.text = "El kapandı → Arka plana alınıyor"
                stopCamera()
                cameraOverlay.visibility = View.GONE
                moveTaskToBack(true)
            }
        }
        lastFrameBrightness = count.toInt().coerceAtLeast(1)
        if (avgBrightness == 0) lastFrameBrightness = 0
    }

    private fun stopCamera() {
        cameraOpen = false
        try { captureSession?.close() } catch (_: Exception) {}
        try { cameraDevice?.close() } catch (_: Exception) {}
        captureSession = null
        cameraDevice = null
    }

    // --- SES & KOMUT ---
    private fun handleMicTap() {
        if (isProcessing) return
        if (isSpeaking) try { tts?.stop() } catch (_: Exception) {}
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestNeededPermissions()
            return
        }
        awaitingCommand = true
        statusBadge.text = "Dinliyorum..."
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
            if (!isSpeaking && !isProcessing && !cameraOpen && !isFinishing && !isDestroyed) {
                startFreshListening()
            }
        }, delayMs)
    }

    private fun startFreshListening() {
        if (isSpeaking || isProcessing || cameraOpen) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        stopListening()
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return

        try {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
            speechRecognizer?.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) { isListening = true }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error: Int) {
                    stopListening()
                    if (!isSpeaking && !isProcessing && !cameraOpen) {
                        statusBadge.text = "Hazır"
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
            statusBadge.text = "Hazır"
            restartWakeWordListening(400)
            return
        }
        val lower = spoken.lowercase(Locale("tr", "TR"))
        val wake = lower.contains("jarvis") || lower.contains("carvis") || lower.contains("çarvis")
        val cmd = if (wake) lower.replace("jarvis", "").replace("carvis", "").replace("çarvis", "").trim()
        else if (awaitingCommand) spoken
        else { restartWakeWordListening(400); return }

        if (cmd.isEmpty()) {
            awaitingCommand = true
            speakText("Buyurun efendim, sizi dinliyorum.")
            return
        }
        awaitingCommand = false
        addChatBubble(cmd, true)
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
                val savedMail = prefs.getString("gmail_address", "") ?: ""
                startActivity(Intent(Intent.ACTION_SENDTO).apply {
                    data = Uri.parse("mailto:$savedMail")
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
                        mainHandler.post { statusBadge.text = "Konuşuyor" }
                    }
                    override fun onDone(id: String?) {
                        isSpeaking = false
                        mainHandler.post {
                            statusBadge.text = "Hazır"
                            restartWakeWordListening(300)
                        }
                    }
                    @Deprecated("Deprecated")
                    override fun onError(id: String?) {
                        isSpeaking = false
                        mainHandler.post { statusBadge.text = "Hazır"; restartWakeWordListening(500) }
                    }
                })
            } catch (_: Exception) {}
        }
    }

    private fun askBackend(command: String) {
        isProcessing = true
        stopListening()
        statusBadge.text = "Düşünüyor..."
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
            addChatBubble(replyText, false)
            speakText(replyText)
            tryHandleLocalPluginAction(command, replyText)
        }
    }

    private fun speakText(text: String) {
        try {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), "JARVIS_REPLY")
        } catch (_: Exception) {
            isSpeaking = false
            statusBadge.text = "Hazır"
            restartWakeWordListening(500)
        }
    }

    override fun onDestroy() {
        scope.cancel()
        stopListening()
        stopCamera()
        try { tts?.shutdown() } catch (_: Exception) {}
        super.onDestroy()
    }
}
