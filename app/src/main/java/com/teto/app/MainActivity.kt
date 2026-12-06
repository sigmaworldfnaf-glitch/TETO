package com.teto.app

import android.app.Activity
import android.app.ActivityManager
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.net.TrafficStats
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.Process
import java.util.concurrent.atomic.AtomicBoolean
import android.os.SystemClock
import android.provider.Settings
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import org.json.JSONObject

class MainActivity : Activity() {

    // Asset da Release Teto-vrm. O repositório precisa estar público para download sem token.
    private companion object {
        const val MODEL_DOWNLOAD_URL =
            "https://github.com/sigmaworldfnaf-glitch/TETO/releases/download/Teto-vrm/teto.vrm"
    }

    private lateinit var web: WebView
    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences(OverlayService.PREFS, MODE_PRIVATE) }

    private var ativa = false
    private var economia = false
    private var bateriaInicio = -1
    private var ultimoRelogio = 0L
    private var ultimoCpuMs = 0L
    private var ultimoBytes = -1L
    private val instalandoModelo = AtomicBoolean(false)

    private val laco = object : Runnable {
        override fun run() {
            enviar()
            handler.postDelayed(this, if (economia) 5000L else 1000L)
        }
    }

    inner class Ponte {
        @JavascriptInterface
        fun setEconomia(valor: Boolean) {
            runOnUiThread { economia = valor }
        }

        @JavascriptInterface
        fun setAtiva(valor: Boolean) {
            runOnUiThread {
                ativa = valor
                bateriaInicio = if (valor) nivelBateria() else -1
            }
        }

        /** true se o VRM já está salvo (e íntegro) no armazenamento privado. */
        @JavascriptInterface
        fun isModelInstalled(): Boolean = VrmEncryption.hasModel(this@MainActivity)

        /** Tamanho do VRM salvo em bytes, ou -1 se não houver modelo. */
        @JavascriptInterface
        fun modelSizeBytes(): Long = VrmEncryption.modelSizeBytes(this@MainActivity)

        @JavascriptInterface
        fun installModel(): String {
            if (VrmEncryption.hasModel(this@MainActivity)) return "installed"
            if (!instalandoModelo.compareAndSet(false, true)) return "installing"

            Thread {
                try {
                    VrmEncryption.downloadAndEncrypt(
                        this@MainActivity,
                        MODEL_DOWNLOAD_URL
                    ) { percent, stage ->
                        val safeStage = JSONObject.quote(stage)
                        runOnUiThread {
                            if (::web.isInitialized) web.evaluateJavascript(
                                "window.TetoModelInstallProgress&&TetoModelInstallProgress($percent,false,$safeStage)", null
                            )
                        }
                    }
                    runOnUiThread {
                        if (::web.isInitialized) {
                            web.evaluateJavascript(
                                "window.TetoModelInstallProgress&&TetoModelInstallProgress(100,true,'')", null
                            )
                            web.evaluateJavascript("window.TetoModelSetInstalled&&TetoModelSetInstalled(true)", null)
                        }
                    }
                } catch (error: Exception) {
                    val message = JSONObject.quote(error.message ?: "Falha ao instalar o modelo")
                    runOnUiThread {
                        if (::web.isInitialized) web.evaluateJavascript(
                            "window.TetoModelInstallProgress&&TetoModelInstallProgress(0,false,$message,true)", null
                        )
                    }
                } finally {
                    instalandoModelo.set(false)
                }
            }.start()
            return "installing"
        }

        @JavascriptInterface
        fun toggleOverlay(): String {
            if (!VrmEncryption.hasModel(this@MainActivity)) return "model_missing"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this@MainActivity)) {
                prefs.edit().putBoolean("pending_overlay_start", true).apply()
                runOnUiThread {
                    try {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                        startActivity(intent)
                    } catch (_: Exception) {
                        prefs.edit().putBoolean("pending_overlay_start", false).apply()
                    }
                }
                return "permission"
            }

            return if (prefs.getBoolean("overlay_active", false)) {
                val intent = Intent(this@MainActivity, OverlayService::class.java).setAction(OverlayService.ACTION_STOP)
                startService(intent)
                "stopped"
            } else {
                startOverlayService()
                "started"
            }
        }

        @JavascriptInterface
        fun applyConfig(json: String) {
            val safeJson = try {
                val parsed = JSONObject(json)
                parsed.toString()
            } catch (_: Exception) {
                return
            }
            prefs.edit().putString(OverlayService.KEY_CONFIG, safeJson).apply()
            if (prefs.getBoolean("overlay_active", false)) {
                val intent = Intent(this@MainActivity, OverlayService::class.java)
                    .setAction(OverlayService.ACTION_CONFIG)
                    .putExtra(OverlayService.EXTRA_CONFIG, safeJson)
                try { startService(intent) } catch (_: Exception) { }
            }
        }

        @JavascriptInterface
        fun overlayPermissionGranted(): Boolean {
            return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this@MainActivity)
        }

        @JavascriptInterface
        fun overlayIsActive(): Boolean = prefs.getBoolean("overlay_active", false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Cria automaticamente a pasta privada do modelo (filesDir/secure).
        try { VrmEncryption.ensureStorage(this) } catch (_: Exception) { }
        web = WebView(this)
        web.setBackgroundColor(Color.BLACK)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.allowFileAccess = true
        web.addJavascriptInterface(Ponte(), "TetoNative")
        WebView.setWebContentsDebuggingEnabled(true)

        // Sem WebViewClient o Android abre links como página externa e a engrenagem não funciona.
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme
                return !(scheme == "file" || scheme == "about" || scheme == "data")
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                atualizarEstadoNaTela()
                web.evaluateJavascript("window.TetoModelSetInstalled&&TetoModelSetInstalled(${VrmEncryption.hasModel(this@MainActivity)})", null)
                enviar()
            }
        }
        // Mostra erros de JavaScript na tela, para sabermos o que está quebrando.
        web.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                if (m.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    Toast.makeText(
                        this@MainActivity,
                        "JS: ${m.message()} (linha ${m.lineNumber()})",
                        Toast.LENGTH_LONG
                    ).show()
                }
                return true
            }
        }

        web.loadUrl("file:///android_asset/web/index.html")
        setContentView(web)
    }

    override fun onResume() {
        super.onResume()
        ultimoRelogio = 0L
        ultimoBytes = -1L
        handler.post(laco)

        if (prefs.getBoolean("pending_overlay_start", false)) {
            prefs.edit().putBoolean("pending_overlay_start", false).apply()
            if (VrmEncryption.hasModel(this) && (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this))) {
                startOverlayService()
            }
        }
        atualizarEstadoNaTela()
    }

    override fun onPause() {
        handler.removeCallbacks(laco)
        super.onPause()
    }

    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    private fun startOverlayService() {
        val intent = Intent(this, OverlayService::class.java).setAction(OverlayService.ACTION_START)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
        prefs.edit().putBoolean("overlay_active", true).apply()
        atualizarEstadoNaTela()
    }

    private fun atualizarEstadoNaTela() {
        if (!::web.isInitialized) return
        val ativo = prefs.getBoolean("overlay_active", false)
        web.post {
            web.evaluateJavascript("window.TetoHomeSetActive && window.TetoHomeSetActive($ativo)", null)
        }
    }

    private fun nivelBateria(): Int {
        val i = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return -1
        val nivel = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val escala = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        return if (nivel < 0 || escala <= 0) -1 else nivel * 100 / escala
    }

    private fun enviar() {
        val am = getSystemService(ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val total = mi.totalMem / 1048576.0
        val livre = mi.availMem / 1048576.0

        val pm = Debug.MemoryInfo()
        Debug.getMemoryInfo(pm)
        val teto = pm.totalPss / 1024.0

        val agora = SystemClock.elapsedRealtime()
        val cpuMs = Process.getElapsedCpuTime()
        val dt = (agora - ultimoRelogio).coerceAtLeast(1L)
        val cpu = if (ultimoRelogio == 0L) 0.0
        else ((cpuMs - ultimoCpuMs) * 100.0 / dt).coerceIn(0.0, 100.0)

        val uid = Process.myUid()
        val rx = TrafficStats.getUidRxBytes(uid)
        val tx = TrafficStats.getUidTxBytes(uid)
        var kbps = 0.0
        if (rx != TrafficStats.UNSUPPORTED.toLong() && tx != TrafficStats.UNSUPPORTED.toLong()) {
            val bytes = rx + tx
            if (ultimoBytes >= 0L && ultimoRelogio != 0L) {
                kbps = ((bytes - ultimoBytes) / 1024.0 / (dt / 1000.0)).coerceAtLeast(0.0)
            }
            ultimoBytes = bytes
        }

        var gasta = 0.0
        if (ativa && bateriaInicio >= 0) {
            val agoraNivel = nivelBateria()
            if (agoraNivel >= 0) gasta = (bateriaInicio - agoraNivel).coerceAtLeast(0).toDouble()
        }

        ultimoRelogio = agora
        ultimoCpuMs = cpuMs

        val rede = minOf(100.0, kbps / 10.0)
        val js = "window.TetoStats&&TetoStats.update({" +
                "ramTeto:$teto,ramLivre:$livre,ramTotal:$total," +
                "cpu:$cpu,bateria:$gasta,rede:$rede,redeKbps:$kbps})"
        if (::web.isInitialized) web.evaluateJavascript(js, null)
    }
}
