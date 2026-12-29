package com.jarvis.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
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
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.os.HandlerThread
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import android.provider.ContactsContract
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
import kotlin.math.hypot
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

    // Kamera ve gerçek el takibi (MediaPipe Hand Landmarker)
    private lateinit var cameraTexture: TextureView
    private lateinit var handCursor: View
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var cameraOpen = false
    private var handTracker: JarvisHandTracker? = null
    private var handFrameBusy = false
    private var lastHandFrameAt = 0L
    private var smoothX = 0.5f
    private var smoothY = 0.5f
    private var lastHandActionTime = 0L
    private var wasPinching = false
    private var selectedHandAppPkg: String? = null
    private val handThread = HandlerThread("JarvisHandFrames").apply { start() }
    private val handHandler = Handler(handThread.looper)

    // Tek mikrofon akışı: Türkçe Vosk tanıma + çift alkış algılama.
    private var voiceEngine: JarvisAudioEngine? = null
    @Volatile private var activityVisible = false

    private var installedApps: List<AppEntry> = emptyList()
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

    data class AppEntry(val label: String, val packageName: String)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("jarvis_plugins", Context.MODE_PRIVATE)
        installedApps = loadInstalledApps()
        selectedHandAppPkg = null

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
        // Mikrofon ve canlı hava verisi için konum izni. Kamera izni yalnızca kamera açılınca istenir.
        val perms = arrayOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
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
        activityVisible = true
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startVoiceEngine()
        }
    }

    override fun onPause() {
        activityVisible = false
        voiceEngine?.pause()
        stopCamera()
        cameraTexture.visibility = View.GONE
        handCursor.visibility = View.GONE
        try { tts?.stop() } catch (_: Exception) {}
        super.onPause()
    }

    private fun startVoiceEngine() {
        if (voiceEngine == null) {
            voiceEngine = JarvisAudioEngine(
                applicationContext,
                onCommand = { command ->
                    mainHandler.post {
                        if (activityVisible && !isProcessing && !isSpeaking && command.isNotBlank()) {
                            askBackend(command)
                        }
                    }
                },
                onStatus = { message ->
                    mainHandler.post {
                        if (activityVisible && !isSpeaking && !isProcessing) {
                            statusText.text = message
                            if (message.contains("DİNLİYOR") || message.contains("KOMUTUNU DİNLEYİYORUM")) {
                                arcReactor.setState(ArcReactorView.State.LISTENING)
                            }
                        }
                    }
                }
            )
        }
        voiceEngine?.startOrResume()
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
            setBackgroundColor(Color.parseColor("#071426"))
        }

        cameraTexture = TextureView(this).apply {
            visibility = View.GONE
            alpha = 0.38f
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        rootFrame.addView(cameraTexture)

        val mainLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(28, 44, 24, 16)
        }

        val title = TextView(this).apply {
            text = "J.A.R.V.I.S."
            textSize = 20f
            setTextColor(Color.parseColor("#70C8FF"))
            letterSpacing = 0.08f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val camBtn = makeIconBtn("◉") { toggleCameraOverlay() }
        val settingsBtn = makeIconBtn("⚙") { showPluginsSettingsDialog() }
        val folderBtn = makeIconBtn("▦") { showAllAppsFolderDialog() }

        topBar.addView(title)
        topBar.addView(camBtn)
        topBar.addView(settingsBtn)
        topBar.addView(folderBtn)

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
            text = "JARVIS DİNLİYOR · ÇİFT ALKIŞLA KOMUT VER"
            textSize = 13f
            setTextColor(Color.parseColor("#8AB8D8"))
            letterSpacing = 0.14f
            gravity = Gravity.CENTER
            typeface = Typeface.MONOSPACE
            setPadding(12, 8, 12, 12)
        }

        replyTextView = TextView(this).apply {
            text = ""
            textSize = 15f
            setTextColor(Color.parseColor("#E4F2FF"))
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

        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(16, 8, 16, 28)
        }

        val bgBtn = TextView(this).apply {
            text = "SON KULLANILANLAR"
            textSize = 12f
            setTextColor(Color.parseColor("#A8DFFF"))
            background = roundedBg("#0E223D", 24f, "#1F5B89")
            setPadding(28, 12, 28, 12)
            setOnClickListener { showBackgroundManagerDialog() }
        }
        bottomBar.addView(bgBtn)

        mainLayout.addView(topBar)
        mainLayout.addView(middleRow)
        mainLayout.addView(bottomBar)
        rootFrame.addView(mainLayout)

        handCursor = View(this).apply {
            visibility = View.GONE
            background = roundedBg("#37B8FF", 30f, "#0E223D")
            layoutParams = FrameLayout.LayoutParams(36, 36)
        }
        rootFrame.addView(handCursor)

        setContentView(rootFrame)
    }

    private fun makeIconBtn(symbol: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = symbol
            textSize = 19f
            setTextColor(Color.parseColor("#A8DFFF"))
            gravity = Gravity.CENTER
            background = roundedBg("#0E223D", 20f, "#1F5B89")
            layoutParams = LinearLayout.LayoutParams(66, 66).apply { leftMargin = 10 }
            setOnClickListener { onClick() }
        }
    }

    private fun populateSideDocks() {
        leftDock.removeAllViews()
        rightDock.removeAllViews()
        installedApps.take(10).forEachIndexed { idx, app ->
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = roundedBg("#0E223D", 16f, "#19466D")
                layoutParams = LinearLayout.LayoutParams(76, 76).apply { bottomMargin = 10 }
                contentDescription = app.label
                setOnClickListener { launchApp(app) }
                setOnLongClickListener {
                    selectedHandAppPkg = app.packageName
                    Toast.makeText(this@MainActivity, "El hareketi hedefi: ${app.label}. Parmağını kıstırarak seç.", Toast.LENGTH_SHORT).show()
                    true
                }
            }
            val icon = ImageView(this).apply {
                try { setImageDrawable(packageManager.getApplicationIcon(app.packageName)) }
                catch (_: Exception) { setImageResource(android.R.drawable.sym_def_app_icon) }
                layoutParams = LinearLayout.LayoutParams(36, 36)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            // Ana ekranda yalnızca uygulama simgesi görünür; erişilebilirlik adı korunur.
            item.contentDescription = app.label
            icon.contentDescription = app.label
            item.addView(icon)
            if (idx % 2 == 0) leftDock.addView(item) else rightDock.addView(item)
        }
    }

    private fun launchApp(app: AppEntry) {
        try {
            val intent = packageManager.getLaunchIntentForPackage(app.packageName)
            if (intent != null) {
                startActivity(intent)
            }
        } catch (_: Exception) {
            Toast.makeText(this, "${app.label} açılamadı", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showAllAppsFolderDialog() {
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#071426")) }
        val grid = GridLayout(this).apply {
            columnCount = 3
            setPadding(14, 14, 14, 14)
        }
        installedApps.forEach { app ->
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = roundedBg("#0E223D", 16f, "#19466D")
                setPadding(6, 12, 6, 10)
                layoutParams = GridLayout.LayoutParams().apply {
                    width = 0
                    height = 104
                    columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                    setMargins(5, 5, 5, 5)
                }
                contentDescription = app.label
                setOnClickListener { launchApp(app) }
            }
            val icon = ImageView(this).apply {
                try { setImageDrawable(packageManager.getApplicationIcon(app.packageName)) }
                catch (_: Exception) { setImageResource(android.R.drawable.sym_def_app_icon) }
                layoutParams = LinearLayout.LayoutParams(40, 40)
            }
            item.contentDescription = app.label
            icon.contentDescription = app.label
            item.addView(icon)
            grid.addView(item)
        }
        scroll.addView(grid)
        AlertDialog.Builder(this)
            .setTitle("Uygulamalar · ${installedApps.size}")
            .setView(scroll)
            .setNegativeButton("Kapat", null)
            .show()
    }

    private fun hasUsageAccess(): Boolean {
        val appOps = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        return try {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName) == AppOpsManager.MODE_ALLOWED
        } catch (_: Exception) { false }
    }

    private fun showBackgroundManagerDialog() {
        if (!hasUsageAccess()) {
            AlertDialog.Builder(this)
                .setTitle("Son kullanılan uygulamalar")
                .setMessage("Son kullanılan uygulamaları listelemek için JARVIS'e kullanım erişimi ver.")
                .setPositiveButton("Ayarları aç") { _, _ ->
                    try { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
                    catch (_: Exception) { Toast.makeText(this, "Kullanım erişimi ayarı açılamadı.", Toast.LENGTH_LONG).show() }
                }
                .setNegativeButton("İptal", null)
                .show()
            return
        }
        val usageManager = getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val now = System.currentTimeMillis()
        val installedByPackage = installedApps.associateBy { it.packageName }
        val recent = try {
            usageManager.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - 24L * 60L * 60L * 1000L, now)
                .asSequence()
                .filter { it.packageName != packageName && it.lastTimeUsed > 0L && installedByPackage.containsKey(it.packageName) }
                .sortedByDescending { it.lastTimeUsed }
                .distinctBy { it.packageName }
                .mapNotNull { installedByPackage[it.packageName] }
                .take(30)
                .toList()
        } catch (_: Exception) { emptyList() }
        if (recent.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Son kullanılan uygulamalar")
                .setMessage("Son 24 saatte listelenebilen uygulama bulunamadı. Kullanım erişimini kontrol et.")
                .setPositiveButton("Tamam", null)
                .show()
            return
        }
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#071426")) }
        val grid = GridLayout(this).apply {
            columnCount = 4
            setPadding(10, 10, 10, 10)
        }
        recent.forEach { app ->
            val tile = FrameLayout(this).apply {
                contentDescription = app.label
                background = roundedBg("#0E223D", 16f, "#1F5B89")
                layoutParams = GridLayout.LayoutParams().apply {
                    width = 0
                    height = 76
                    columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                    setMargins(4, 4, 4, 4)
                }
                setOnClickListener { launchApp(app) }
                setOnLongClickListener {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle(app.label)
                        .setMessage("Android, sıradan uygulamalara başka uygulamaları zorla kapatma yetkisi vermez. Uygulama bilgilerine gidip sistemin izin verdiği şekilde durdurabilirsin.")
                        .setPositiveButton("Uygulama bilgileri") { _, _ -> openAppInfo(app) }
                        .setNegativeButton("İptal", null)
                        .show()
                    true
                }
            }
            val icon = ImageView(this).apply {
                try { setImageDrawable(packageManager.getApplicationIcon(app.packageName)) }
                catch (_: Exception) { setImageResource(android.R.drawable.sym_def_app_icon) }
                contentDescription = app.label
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = FrameLayout.LayoutParams(42, 42, Gravity.CENTER)
            }
            tile.addView(icon)
            grid.addView(tile)
        }
        scroll.addView(grid)
        AlertDialog.Builder(this)
            .setTitle("Son kullanılanlar · simgeye dokun: aç / basılı tut: bilgi")
            .setView(scroll)
            .setNegativeButton("Kapat", null)
            .show()
    }

    private fun openAppInfo(app: AppEntry) {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${app.packageName}")
            })
        } catch (_: Exception) {
            Toast.makeText(this, "Uygulama bilgileri açılamadı.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showPluginsSettingsDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#071426"))
            setPadding(40, 28, 40, 16)
        }
        fun addRow(label: String, key: String, def: Boolean): Switch {
            return Switch(this).apply {
                text = label
                textSize = 15f
                setTextColor(Color.parseColor("#E4F2FF"))
                isChecked = prefs.getBoolean(key, def)
                setPadding(0, 14, 0, 14)
                container.addView(this)
            }
        }
        val gmailSw = addRow("Gmail", "plugin_gmail", true)
        val waSw = addRow("WhatsApp", "plugin_whatsapp", true)
        val calSw = addRow("Takvim", "plugin_calendar", true)
        val conSw = addRow("Rehber", "plugin_contacts", true)
        val smsSw = addRow("SMS", "plugin_sms", true)
        val camSw = addRow("Kamera ve el takibi", "plugin_camera", true)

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

    private fun handleReactorTap() {
        if (isProcessing) return
        if (isSpeaking) try { tts?.stop() } catch (_: Exception) {}
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 100)
            return
        }
        startVoiceEngine()
        voiceEngine?.armForCommand()
        statusText.text = "KOMUTUNU DİNLEYİYORUM"
    }

    private fun toggleCameraOverlay() {
        if (!prefs.getBoolean("plugin_camera", true)) {
            Toast.makeText(this, "Kamera eklentisi ayarlardan kapalı.", Toast.LENGTH_SHORT).show()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 101)
            Toast.makeText(this, "Kamera iznini verip kamera düğmesine yeniden bas.", Toast.LENGTH_SHORT).show()
            return
        }
        if (cameraOpen) {
            stopCamera()
            cameraTexture.visibility = View.GONE
            handCursor.visibility = View.GONE
            statusText.text = "JARVIS DİNLİYOR · ÇİFT ALKIŞLA KOMUT VER"
        } else {
            cameraTexture.visibility = View.VISIBLE
            handCursor.visibility = View.VISIBLE
            statusText.text = "PARMAĞINI İZLİYORUM · SIKIŞTIRARAK SEÇ"
            startCamera()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startCamera() {
        ensureHandTracker()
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

    private fun ensureHandTracker() {
        if (handTracker != null) return
        val tracker = JarvisHandTracker(applicationContext)
        handTracker = tracker
        tracker.initialize { success, message ->
            mainHandler.post {
                if (success) {
                    if (cameraOpen) statusText.text = "EL TAKİBİ AKTİF · PARMAĞINI İZLİYORUM"
                } else {
                    handTracker = null // tekrar açıldığında modeli yeniden indirmeyi/kurmayı denesin
                    statusText.text = "EL MODELİ YÜKLENEMEDİ"
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun processHandTrackingFrame() {
        if (!cameraOpen || handFrameBusy) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastHandFrameAt < 110L) return // yaklaşık 9 kare/sn, ana arayüzü kilitleme
        lastHandFrameAt = now
        val bitmap = try { cameraTexture.getBitmap(256, 256) } catch (_: Exception) { null } ?: return
        handFrameBusy = true
        handHandler.post frameWork@{
            val result = try { handTracker?.detect(bitmap) } catch (_: Exception) { null }
            bitmap.recycle()
            mainHandler.post resultUpdate@{
                handFrameBusy = false
                if (!cameraOpen) return@resultUpdate
                if (result == null) {
                    handCursor.visibility = View.GONE
                    wasPinching = false
                    return@resultUpdate
                }
                handCursor.visibility = View.VISIBLE
                val parent = handCursor.parent as? View ?: return@resultUpdate
                // Ön kamera görüntüsünde X ekseni ayna yönünde kullanılır.
                val targetX = (1f - result.indexX).coerceIn(0f, 1f)
                val targetY = result.indexY.coerceIn(0f, 1f)
                smoothX += (targetX - smoothX) * 0.32f
                smoothY += (targetY - smoothY) * 0.32f
                handCursor.x = (smoothX * parent.width - handCursor.width / 2f)
                    .coerceIn(0f, (parent.width - handCursor.width).coerceAtLeast(0).toFloat())
                handCursor.y = (smoothY * parent.height - handCursor.height / 2f)
                    .coerceIn(0f, (parent.height - handCursor.height).coerceAtLeast(0).toFloat())

                val justPinched = result.isPinching && !wasPinching
                wasPinching = result.isPinching
                if (justPinched && SystemClock.elapsedRealtime() - lastHandActionTime > 1200L) {
                    lastHandActionTime = SystemClock.elapsedRealtime()
                    val app = installedApps.firstOrNull { it.packageName == selectedHandAppPkg }
                    if (app != null) launchApp(app)
                    else Toast.makeText(this@MainActivity, "Önce yandaki bir uygulamaya uzun basıp el takibi hedefini seç.", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun stopCamera() {
        cameraOpen = false
        try { captureSession?.close() } catch (_: Exception) {}
        try { cameraDevice?.close() } catch (_: Exception) {}
        captureSession = null
        cameraDevice = null
    }

    // Dönüş değeri: paylaşım intent'i gerçekten başlatıldıysa işlem türü.
    private fun tryHandleLocalPluginAction(command: String, replyText: String): String? {
        val lower = command.lowercase(Locale("tr", "TR"))
        val sendVerb = Regex("""(^|[\s,.;!?'"’])(?:at|gönder|yolla|paylaş|ilet)(?=$|[\s,.;!?'"’])""").containsMatchIn(lower)
        val asksWhatsAppShare = ((lower.contains("whatsapp") || lower.contains("whats app")) && sendVerb) ||
            lower.contains("mesaj gönder") || lower.contains("mesaj at")
        if (asksWhatsAppShare && prefs.getBoolean("plugin_whatsapp", true)) {
            return try {
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    setPackage("com.whatsapp")
                    putExtra(Intent.EXTRA_TEXT, replyText)
                }
                startActivity(Intent.createChooser(shareIntent, "JARVIS raporunu WhatsApp ile gönder"))
                "whatsapp"
            } catch (_: Exception) {
                Toast.makeText(this, "WhatsApp açılamadı veya cihazda kurulu değil.", Toast.LENGTH_LONG).show()
                null
            }
        }
        val asksEmailShare = lower.contains("mail at") || lower.contains("e-posta gönder") ||
            (lower.contains("gmail") && sendVerb)
        if (asksEmailShare && prefs.getBoolean("plugin_gmail", true)) {
            return try {
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SENDTO).apply {
                    data = Uri.parse("mailto:")
                    putExtra(Intent.EXTRA_SUBJECT, "JARVIS raporu")
                    putExtra(Intent.EXTRA_TEXT, replyText)
                }, "JARVIS metnini e-posta ile gönder"))
                "email"
            } catch (_: Exception) { null }
        }
        if (((lower.contains("sms") || lower.contains("kısa mesaj")) && sendVerb) && prefs.getBoolean("plugin_sms", true)) {
            return try {
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SENDTO).apply {
                    data = Uri.parse("smsto:")
                    putExtra("sms_body", replyText)
                }, "JARVIS metnini SMS ile gönder"))
                "sms"
            } catch (_: Exception) { null }
        }
        if ((lower.contains("rehberi aç") || lower.contains("kişileri aç") || lower.contains("rehberimi aç")) && prefs.getBoolean("plugin_contacts", true)) {
            return try {
                startActivity(Intent(Intent.ACTION_VIEW, ContactsContract.Contacts.CONTENT_URI))
                "contacts"
            } catch (_: Exception) { null }
        }
        if ((lower.contains("takvim") || lower.contains("etkinlik")) && prefs.getBoolean("plugin_calendar", true)) {
            return try {
                startActivity(Intent(Intent.ACTION_INSERT).apply {
                    data = CalendarContract.Events.CONTENT_URI
                    putExtra(CalendarContract.Events.TITLE, "JARVIS etkinliği")
                    putExtra(CalendarContract.Events.DESCRIPTION, replyText)
                })
                "calendar"
            } catch (_: Exception) { null }
        }
        if (lower.contains("kamerayı aç") || lower.contains("kamera aç") || lower.contains("el takibi aç") || lower.contains("el takip")) {
            toggleCameraOverlay()
            return "camera"
        }
        return null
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
                        voiceEngine?.pause()
                        mainHandler.post {
                            statusText.text = "KONUŞUYOR..."
                            arcReactor.setState(ArcReactorView.State.SPEAKING)
                        }
                    }
                    override fun onDone(id: String?) {
                        isSpeaking = false
                        mainHandler.post {
                            statusText.text = "JARVIS DİNLİYOR · ÇİFT ALKIŞLA KOMUT VER"
                            arcReactor.setState(ArcReactorView.State.IDLE)
                            if (activityVisible) voiceEngine?.startOrResume()
                        }
                    }
                    @Deprecated("Deprecated")
                    override fun onError(id: String?) {
                        isSpeaking = false
                        mainHandler.post {
                            statusText.text = "JARVIS DİNLİYOR · ÇİFT ALKIŞLA KOMUT VER"
                            arcReactor.setState(ArcReactorView.State.IDLE)
                            if (activityVisible) voiceEngine?.startOrResume()
                        }
                    }
                })
            } catch (_: Exception) {}
        }
    }

    private fun askBackend(command: String) {
        if (isProcessing || command.isBlank()) return
        isProcessing = true
        voiceEngine?.pause()
        statusText.text = "DÜŞÜNÜYORUM"
        arcReactor.setState(ArcReactorView.State.THINKING)
        val loc = getLastLocation()

        scope.launch {
            var replyText = "Yanıt alınamadı."
            var requestError: String? = null
            withContext(Dispatchers.IO) {
                try {
                    val pluginsJson = JSONObject()
                        .put("gmail", prefs.getBoolean("plugin_gmail", true))
                        .put("whatsapp", prefs.getBoolean("plugin_whatsapp", true))
                        .put("calendar", prefs.getBoolean("plugin_calendar", true))
                        .put("contacts", prefs.getBoolean("plugin_contacts", true))
                        .put("sms", prefs.getBoolean("plugin_sms", true))
                        .put("camera", prefs.getBoolean("plugin_camera", true))
                    val reqJson = JSONObject().put("prompt", command).put("plugins", pluginsJson)
                    if (loc != null) {
                        reqJson.put("lat", loc.latitude)
                        reqJson.put("lon", loc.longitude)
                    }
                    val body = reqJson.toString().toRequestBody("application/json".toMediaType())
                    val req = Request.Builder().url(BACKEND_URL).post(body).build()
                    httpClient.newCall(req).execute().use { res ->
                        val raw = res.body?.string().orEmpty()
                        val resJson = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
                        if (!res.isSuccessful) {
                            requestError = resJson.optString("error", "Sunucu HTTP ${res.code} hatası verdi.")
                            replyText = requestError ?: "Sunucu hatası."
                        } else {
                            replyText = resJson.optString("reply",
                                resJson.optString("response",
                                    resJson.optString("text",
                                        resJson.optString("answer", "Yanıt alınamadı."))))
                        }
                    }
                } catch (e: Exception) {
                    requestError = e.message ?: "Bağlantı hatası"
                    replyText = "Sunucuya ulaşılamadı. İnternet bağlantısını kontrol et."
                }
            }
            isProcessing = false
            replyTextView.text = replyText
            val action = if (requestError == null) tryHandleLocalPluginAction(command, replyText) else null
            when (action) {
                "whatsapp" -> {
                    statusText.text = "RAPOR WHATSAPP'A HAZIRLANDI"
                    arcReactor.setState(ArcReactorView.State.IDLE)
                    Toast.makeText(this@MainActivity, "Hazırlanan raporu WhatsApp'ta kendinle olan sohbeti seçip Gönder'e bas.", Toast.LENGTH_LONG).show()
                    // Rapor metnini sesli okumuyoruz. WhatsApp paylaşım ekranına kullanıcı komutunu değil, yanıtı aktarırız.
                }
                "email" -> {
                    statusText.text = "E-POSTA TASLAĞI HAZIR"
                    arcReactor.setState(ArcReactorView.State.IDLE)
                }
                "sms" -> {
                    statusText.text = "SMS TASLAĞI HAZIR"
                    arcReactor.setState(ArcReactorView.State.IDLE)
                }
                "contacts", "calendar", "camera" -> {
                    speakText(replyText)
                }
                else -> speakText(replyText)
            }
        }
    }

    private fun speakText(text: String) {
        voiceEngine?.pause()
        try {
            val engine = tts
            if (engine == null) {
                if (activityVisible) voiceEngine?.startOrResume()
                statusText.text = text
                return
            }
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), "JARVIS_REPLY")
        } catch (_: Exception) {
            isSpeaking = false
            statusText.text = "JARVIS DİNLİYOR · ÇİFT ALKIŞLA KOMUT VER"
            arcReactor.setState(ArcReactorView.State.IDLE)
            if (activityVisible) voiceEngine?.startOrResume()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        voiceEngine?.stop()
        voiceEngine = null
        stopCamera()
        handHandler.post {
            try { handTracker?.close() } catch (_: Exception) {}
            handThread.quitSafely()
        }
        try { tts?.shutdown() } catch (_: Exception) {}
        super.onDestroy()
    }

}

class ArcReactorView(context: Context) : View(context) {
    enum class State { IDLE, LISTENING, THINKING, SPEAKING }
    private var state = State.IDLE
    private var angle = 0f
    private var audioLevel = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f
        strokeCap = Paint.Cap.ROUND
    }

    init { setLayerType(View.LAYER_TYPE_SOFTWARE, null) }

    fun setState(newState: State) { state = newState; invalidate() }
    fun setAudioLevel(rms: Float) { audioLevel = rms.coerceIn(0f, 12f); invalidate() }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val radius = (minOf(width, height) * 0.31f).coerceAtLeast(42f) + audioLevel * 0.8f
        angle = (angle + when (state) {
            State.IDLE -> 0.22f
            State.LISTENING -> 1.3f
            State.THINKING -> 2.0f
            State.SPEAKING -> 0.9f
        }) % 360f

        // Sade lacivert ve mavi tonlarında reaktör.
        paint.shader = RadialGradient(
            cx - radius * 0.28f, cy - radius * 0.34f, radius * 1.4f,
            intArrayOf(Color.parseColor("#37B8FF"), Color.parseColor("#071426"), Color.parseColor("#12365A")),
            floatArrayOf(0f, 0.62f, 1f), Shader.TileMode.CLAMP
        )
        paint.setShadowLayer(22f, 0f, 12f, Color.argb(38, 98, 69, 36))
        canvas.drawCircle(cx, cy, radius, paint)
        paint.clearShadowLayer()
        paint.shader = null

        // İnce mavi halkalar hareketi belli eder; görünüm sade kalır.
        ringPaint.color = when (state) {
            State.IDLE -> Color.parseColor("#1F5B89")
            State.LISTENING -> Color.parseColor("#37B8FF")
            State.THINKING -> Color.parseColor("#2188C8")
            State.SPEAKING -> Color.parseColor("#78D2FF")
        }
        ringPaint.alpha = 190
        val arcRect = RectF(cx - radius * 1.18f, cy - radius * 1.18f, cx + radius * 1.18f, cy + radius * 1.18f)
        canvas.drawArc(arcRect, angle, 58f, false, ringPaint)
        canvas.drawArc(arcRect, angle + 180f, 58f, false, ringPaint)
        ringPaint.alpha = 100
        val inner = RectF(cx - radius * 0.83f, cy - radius * 0.83f, cx + radius * 0.83f, cy + radius * 0.83f)
        canvas.drawArc(inner, -angle * 0.7f + 35f, 42f, false, ringPaint)
        postInvalidateDelayed(50L)
    }
}
