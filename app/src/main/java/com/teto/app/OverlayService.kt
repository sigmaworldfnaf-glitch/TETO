package com.teto.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

/** Janela flutuante e física 2D de posicionamento da companheira. */
class OverlayService : Service() {

    companion object {
        const val PREFS = "teto_overlay"
        const val KEY_CONFIG = "overlay_config"
        const val EXTRA_CONFIG = "config_json"
        const val ACTION_START = "com.teto.app.overlay.START"
        const val ACTION_STOP = "com.teto.app.overlay.STOP"
        const val ACTION_CONFIG = "com.teto.app.overlay.CONFIG"
        private const val CHANNEL_ID = "teto_companion"
        private const val NOTIFICATION_ID = 731
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var windowManager: WindowManager
    private lateinit var assetLoader: WebViewAssetLoader
    private var root: FrameLayout? = null
    private var characterView: WebView? = null
    private var windowParams: WindowManager.LayoutParams? = null

    private var density = 1f
    private var screenWidth = 0
    private var screenHeight = 0
    private var windowWidth = 0
    private var windowHeight = 0
    private var minY = 0
    private var maxY = 0
    private var x = 0f
    private var y = 0f
    private var vx = 0f
    private var vy = 0f
    private var dragging = false
    private var lastTick = 0L
    private var nextWanderAt = 0L
    private var walkUntil = 0L
    private var config = JSONObject()
    private var attached = false
    private var deviceIsLowRam = false
    private var lastReportedWalking = false
    private var lastReportedDirection = 1
    private var lastAppliedX = Int.MIN_VALUE
    private var lastAppliedY = Int.MIN_VALUE
    private var lastAppliedW = -1
    private var lastAppliedH = -1

    private val physicsLoop = object : Runnable {
        override fun run() {
            tickPhysics()
            // Respeita o FPS escolhido nas configurações (a Economia já envia 30).
            val fps = config.optInt("fps", 60).coerceIn(30, 60)
            handler.postDelayed(this, if (fps <= 30) 33L else 16L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        deviceIsLowRam = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            (getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager).isLowRamDevice
        } else false
        assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/model/", object : WebViewAssetLoader.PathHandler {
                override fun handle(path: String): android.webkit.WebResourceResponse? {
                    if (path != "teto.vrm") return null
                    return try {
                        // Próximas inicializações: lê direto do armazenamento do celular.
                        if (!VrmEncryption.hasModel(this@OverlayService)) {
                            throw IllegalStateException(
                                "Modelo não instalado. Abra o app Teto e toque em Ativar Teto para baixá-lo."
                            )
                        }
                        val headers = mutableMapOf("Cache-Control" to "no-store")
                        val size = VrmEncryption.modelSizeBytes(this@OverlayService)
                        if (size > 0L) headers["Content-Length"] = size.toString()
                        android.webkit.WebResourceResponse(
                            "model/gltf-binary",
                            null,
                            200,
                            "OK",
                            headers,
                            VrmEncryption.openDecryptedStream(this@OverlayService)
                        )
                    } catch (error: Exception) {
                        android.util.Log.e("TetoOverlay", "Falha ao abrir o VRM", error)
                        val detail = error.message ?: error.javaClass.simpleName
                        android.webkit.WebResourceResponse(
                            "text/plain",
                            "UTF-8",
                            500,
                            "VRM load failed",
                            mapOf("Cache-Control" to "no-store"),
                            java.io.ByteArrayInputStream(detail.toByteArray(Charsets.UTF_8))
                        )
                    }
                }
            })
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        loadConfig()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopOverlay()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_CONFIG -> {
                val json = intent.getStringExtra(EXTRA_CONFIG)
                if (!json.isNullOrBlank()) applyConfig(json)
                if (!attached && getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("overlay_active", false)) {
                    startOverlayNow()
                }
                return START_STICKY
            }
            ACTION_START -> startOverlayNow()
            null -> {
                if (!getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("overlay_active", false)) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startOverlayNow()
            }
        }
        return START_STICKY
    }

    private fun startOverlayNow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("overlay_active", false).apply()
            stopSelf()
            return
        }
        startAsForeground()
        if (!attached) attachOverlay()
        startPhysics()
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("overlay_active", true).apply()
    }

    private fun startAsForeground() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Teto ativa", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Mantém a Teto flutuando sobre outros aplicativos"
                    setShowBadge(false)
                }
            )
        }
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        )
        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("Teto está por aqui")
                .setContentText("Toque para abrir as configurações da companheira")
                .setContentIntent(openApp)
                .setOngoing(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("Teto está por aqui")
                .setContentText("Toque para abrir as configurações da companheira")
                .setContentIntent(openApp)
                .setOngoing(true)
                .build()
        }
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun attachOverlay() {
        readDisplayBounds()
        computeWindowSize()
        x = ((screenWidth - windowWidth) / 2f).coerceAtLeast(0f)
        y = minY.toFloat()

        @Suppress("DEPRECATION")
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_PHONE

        windowParams = WindowManager.LayoutParams(
            windowWidth,
            windowHeight,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = this@OverlayService.x.toInt()
            y = this@OverlayService.y.toInt()
            alpha = 1f
        }

        val container = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            clipChildren = false
            clipToPadding = false
        }
        val web = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setLayerType(android.view.View.LAYER_TYPE_HARDWARE, null)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            addJavascriptInterface(OverlayBridge(), "TetoOverlayNative")
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: android.webkit.WebResourceRequest) =
                    assetLoader.shouldInterceptRequest(request.url)
            }
        }
        container.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root = container
        characterView = web
        try {
            windowManager.addView(container, windowParams)
            attached = true
            web.loadUrl("https://appassets.androidplatform.net/assets/web/overlay/index.html")
            web.postDelayed({ sendConfigToRenderer() }, 900L)
        } catch (_: Exception) {
            attached = false
            stopSelf()
        }
    }

    private inner class OverlayBridge {
        @JavascriptInterface fun isModelInstalled(): Boolean = VrmEncryption.hasModel(this@OverlayService)
        @JavascriptInterface fun getConfigJson(): String = config.toString()
        @JavascriptInterface fun getDeviceProfileJson(): String {
            val am = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
            val memory = android.app.ActivityManager.MemoryInfo()
            am.getMemoryInfo(memory)
            val lowRam = deviceIsLowRam
            val totalMb = memory.totalMem / (1024L * 1024L)
            val cores = Runtime.getRuntime().availableProcessors()
            return JSONObject().put("totalRamMb", totalMb).put("cores", cores)
                .put("lowRam", lowRam).put("sdk", Build.VERSION.SDK_INT).toString()
        }
        @JavascriptInterface fun dragBy(dxDp: Float, dyDp: Float) {
            handler.post {
                if (!dragging) dragging = true
                x = (x + dxDp * density).coerceIn(0f, (screenWidth - windowWidth).toFloat())
                y = (y + dyDp * density).coerceIn(minY.toFloat(), maxY.toFloat())
                vx = 0f; vy = 0f
                updateWindowPosition()
            }
        }
        @JavascriptInterface fun beginDrag() {
            handler.post {
                dragging = true
                vx = 0f; vy = 0f
                syncMotionState()
            }
        }
        @JavascriptInterface fun release(vxDp: Float, vyDp: Float) {
            handler.post {
                dragging = false
                vx = (vxDp * density).coerceIn(-900f * density, 900f * density)
                vy = (vyDp * density).coerceIn(-900f * density, 1200f * density)
                syncMotionState()
            }
        }
    }

    /**
     * Tamanho da janela = tamanho base (pela tela) x escala escolhida em
     * Configurações > Visual > "Tamanho da Teto" (50% a 150%). A escala é limitada
     * para que a janela inteira caiba na tela sem deformar a proporção.
     */
    private fun computeWindowSize() {
        val minSideDp = min(screenWidth, screenHeight) / density
        val baseW = min(260f, max(150f, minSideDp * 0.62f)) * density
        val baseH = min(460f, max(270f, (screenHeight / density) * 0.56f)) * density
        val wanted = config.optInt("tamanho", 100).coerceIn(50, 150) / 100f
        val fit = min(screenWidth * 0.90f / baseW, screenHeight * 0.78f / baseH)
        val scale = min(wanted, fit)
        windowWidth = (baseW * scale).toInt().coerceAtLeast(1)
        windowHeight = (baseH * scale).toInt().coerceAtLeast(1)
        maxY = max(minY, screenHeight - windowHeight - navigationBarHeight())
    }

    /** Aplica ao vivo uma nova escala, mantendo a Teto centralizada e no chão. */
    private fun applyWindowSizeFromConfig() {
        if (!attached) return
        val oldW = windowWidth
        val oldH = windowHeight
        val oldMaxY = maxY
        computeWindowSize()
        if (oldW == windowWidth && oldH == windowHeight) return
        windowParams?.width = windowWidth
        windowParams?.height = windowHeight
        val wasOnFloor = y >= oldMaxY - 2f
        x = (x + (oldW - windowWidth) / 2f).coerceIn(0f, max(0, screenWidth - windowWidth).toFloat())
        y = if (wasOnFloor) maxY.toFloat() else y.coerceIn(minY.toFloat(), maxY.toFloat())
        updateWindowPosition()
    }

    private fun readDisplayBounds() {
        density = resources.displayMetrics.density.coerceAtLeast(1f)
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
        minY = statusBarHeight()
    }

    private fun statusBarHeight(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else 0
    }

    private fun navigationBarHeight(): Int {
        val id = resources.getIdentifier("navigation_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else 0
    }

    private fun startPhysics() {
        lastTick = android.os.SystemClock.elapsedRealtime()
        nextWanderAt = lastTick + 1700L
        handler.removeCallbacks(physicsLoop)
        handler.post(physicsLoop)
    }

    private fun tickPhysics() {
        if (!attached || dragging) return
        val now = android.os.SystemClock.elapsedRealtime()
        val dt = ((now - lastTick).coerceIn(1L, 50L) / 1000f)
        lastTick = now
        readDisplayBoundsIfChanged()

        val gravity = 1850f * density
        val floorY = max(minY, screenHeight - windowHeight - navigationBarHeight()).toFloat()
        val rightLimit = max(0, screenWidth - windowWidth).toFloat()

        vy = min(vy + gravity * dt, 2500f * density)
        x += vx * dt
        y += vy * dt

        if (x < 0f) { x = 0f; vx = abs(vx) * 0.55f }
        if (x > rightLimit) { x = rightLimit; vx = -abs(vx) * 0.55f }
        if (y < minY) { y = minY.toFloat(); vy = max(0f, vy) }
        if (y >= floorY) {
            y = floorY
            val impactSpeed = vy
            vy = if (impactSpeed > 720f * density) -impactSpeed * 0.10f else 0f
            if (abs(vx) > 7f * density) {
                vx *= 0.86f.pow(dt * 60f)
            } else {
                vx = 0f
                if (now >= nextWanderAt) {
                    vx = (if (Random.nextBoolean()) 1f else -1f) * Random.nextInt(22, 39) * density
                    walkUntil = now + Random.nextLong(1300L, 3100L)
                    nextWanderAt = walkUntil + Random.nextLong(900L, 2200L)
                }
            }
            if (walkUntil > 0L && now >= walkUntil) {
                vx = 0f
                walkUntil = 0L
            }
        }
        updateWindowPosition()
        syncMotionState()
    }

    private fun syncMotionState() {
        val walking = !dragging && abs(vx) > 7f * density && y >= maxY - 2f
        val direction = if (vx < 0f) -1 else 1
        if (walking == lastReportedWalking && direction == lastReportedDirection) return
        lastReportedWalking = walking
        lastReportedDirection = direction
        characterView?.post {
            characterView?.evaluateJavascript(
                "window.TetoMotionSpeed=${if (walking) 1 else 0};window.TetoMotionDirection=$direction", null
            )
        }
    }

    private fun readDisplayBoundsIfChanged() {
        val oldW = screenWidth
        val oldH = screenHeight
        readDisplayBounds()
        if (oldW != screenWidth || oldH != screenHeight) {
            computeWindowSize()
            windowParams?.width = windowWidth
            windowParams?.height = windowHeight
            maxY = max(minY, screenHeight - windowHeight - navigationBarHeight())
            x = x.coerceIn(0f, max(0, screenWidth - windowWidth).toFloat())
            y = y.coerceIn(minY.toFloat(), maxY.toFloat())
            updateWindowPosition()
        }
    }

    private fun updateWindowPosition() {
        val params = windowParams ?: return
        val view = root ?: return
        params.x = x.toInt()
        params.y = y.toInt()
        // Só reposiciona a janela quando algo mudou (economiza CPU com a Teto parada).
        if (params.x == lastAppliedX && params.y == lastAppliedY &&
            params.width == lastAppliedW && params.height == lastAppliedH) return
        lastAppliedX = params.x; lastAppliedY = params.y
        lastAppliedW = params.width; lastAppliedH = params.height
        try { windowManager.updateViewLayout(view, params) } catch (_: Exception) { }
    }

    private fun loadConfig() {
        val raw = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_CONFIG, null)
        config = try { if (raw.isNullOrBlank()) JSONObject() else JSONObject(raw) } catch (_: Exception) { JSONObject() }
    }

    private fun applyConfig(json: String) {
        config = try { JSONObject(json) } catch (_: Exception) { return }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_CONFIG, config.toString()).apply()
        applyWindowSizeFromConfig()
        sendConfigToRenderer()
    }

    private fun sendConfigToRenderer() {
        val view = characterView ?: return
        val json = config.toString()
        view.post { view.evaluateJavascript("window.TetoRenderer && window.TetoRenderer.setConfig($json)", null) }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        readDisplayBoundsIfChanged()
    }

    @Suppress("DEPRECATION")
    private fun stopOverlay() {
        handler.removeCallbacks(physicsLoop)
        val view = root
        if (view != null && attached) {
            try { windowManager.removeView(view) } catch (_: Exception) { }
        }
        try { characterView?.destroy() } catch (_: Exception) { }
        root = null
        characterView = null
        windowParams = null
        attached = false
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("overlay_active", false).apply()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
        else stopForeground(true)
    }

    override fun onDestroy() {
        stopOverlay()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
