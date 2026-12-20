package com.employeeexperience.meucelular

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebChromeClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * O celular É o navegador (decisão de 20/12/2026, ver roadmap.md). Em vez de
 * capturar a TELA do sistema (MediaProjection — que o Android bloqueia por
 * sessão com a permissão "Começar a gravar", esbarra em FLAG_SECURE nas telas
 * de banco e dispara o padrão stalkerware do Play Protect), este controlador
 * sobe um WebView numa janela de sobreposição INVISÍVEL (alpha 0) e:
 *
 *  - captura o conteúdo desenhando o próprio WebView num Bitmap (View.draw),
 *    não a tela — então não há permissão de captura, não há FLAG_SECURE (que é
 *    marca do app NATIVO do banco, não da web) e o conteúdo nunca aparece na
 *    tela física (privacidade local de graça: quem está perto do aparelho não
 *    vê o que o operador faz remotamente);
 *  - injeta toque/arraste direto no WebView (dispatchTouchEvent), sem
 *    AccessibilityService.
 *
 * Reaproveita o mesmo backend de frames (ApiClient.sendFrame → bucket
 * device-frames → painel em polling) e de toques (ApiClient.fetchPendingInputs
 * → session_inputs). Só muda a FONTE do frame e o DESTINO do toque.
 *
 * NÃO testado em hardware — exige recompilar o APK (GitHub Actions) e
 * reinstalar. Pontos prováveis de ajuste: render do WebView com a tela
 * apagada (mitigado com LAYER_TYPE_SOFTWARE + wake lock) e sites que recusam
 * WebView (mitigado com user-agent de Chrome mobile).
 */
class WebBrowserController(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val apiClient = ApiClient()

    private var webView: WebView? = null
    private var scope: CoroutineScope? = null
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile private var frameWidth = 0
    @Volatile private var frameHeight = 0

    @Volatile
    var running: Boolean = false
        private set

    fun start(deviceId: String, deviceSecret: String, startUrl: String) {
        if (running) return
        running = true
        acquireWakeLock()
        mainHandler.post { attachWebView(startUrl) }
        val s = CoroutineScope(Dispatchers.IO + Job())
        scope = s
        s.launch { frameLoop(deviceId, deviceSecret) }
    }

    fun stop() {
        if (!running) return
        running = false
        scope?.cancel()
        scope = null
        mainHandler.post { detachWebView() }
        releaseWakeLock()
    }

    fun handleInput(input: ApiClient.PendingInput) {
        when (input.kind) {
            "tap" -> mainHandler.post { dispatchTap(input.x * frameWidth, input.y * frameHeight) }
            "swipe" -> {
                val x2 = input.x2 ?: input.x
                val y2 = input.y2 ?: input.y
                mainHandler.post {
                    dispatchSwipe(
                        input.x * frameWidth, input.y * frameHeight,
                        x2 * frameWidth, y2 * frameHeight,
                        input.durationMs ?: 200L,
                    )
                }
            }
            "navigate" -> input.url?.let { url -> mainHandler.post { webView?.loadUrl(normalizeUrl(url)) } }
            "type" -> input.text?.let { text -> mainHandler.post { typeIntoFocused(text) } }
            "back" -> mainHandler.post { webView?.let { if (it.canGoBack()) it.goBack() } }
            "reload" -> mainHandler.post { webView?.reload() }
        }
    }

    // ---- Ciclo de vida do WebView (main thread) ----

    private fun attachWebView(startUrl: String) {
        val existing = webView
        if (existing != null) {
            existing.loadUrl(normalizeUrl(startUrl))
            return
        }
        val metrics = context.resources.displayMetrics
        frameWidth = metrics.widthPixels.coerceAtLeast(1)
        frameHeight = metrics.heightPixels.coerceAtLeast(1)

        val wv = WebView(context)
        @Suppress("SetJavaScriptEnabled")
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            userAgentString = MOBILE_UA
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = false
        }
        wv.webChromeClient = WebChromeClient()
        // Camada de software: garante que draw() capture o conteúdo atual mesmo
        // com a janela invisível ou a tela apagada.
        wv.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        webView = wv

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val lp = WindowManager.LayoutParams(
            frameWidth,
            frameHeight,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        )
        // Invisível na tela física (o conteúdo é capturado por draw(), não
        // mostrado); gravidade no canto para o mapeamento de toque bater.
        lp.alpha = 0f
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = 0
        lp.y = 0
        try {
            windowManager.addView(wv, lp)
        } catch (e: Exception) {
            // Sem a permissão "aparecer sobre outros apps": não dá para montar
            // o navegador. O MainActivity pede essa permissão ao ativar.
            webView = null
            return
        }
        wv.loadUrl(normalizeUrl(startUrl))
    }

    private fun detachWebView() {
        val wv = webView ?: return
        webView = null
        try {
            windowManager.removeView(wv)
        } catch (_: Exception) {
        }
        try {
            wv.loadUrl("about:blank")
            wv.stopLoading()
            wv.destroy()
        } catch (_: Exception) {
        }
    }

    // ---- Captura + envio (IO thread) ----

    private suspend fun frameLoop(deviceId: String, deviceSecret: String) {
        val s = scope ?: return
        while (s.isActive) {
            try {
                val jpeg = snapshotJpeg()
                if (jpeg != null) {
                    val base64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
                    val active = apiClient.sendFrame(deviceId, deviceSecret, base64)
                    if (!active) {
                        stop()
                        return
                    }
                }
                val inputs = apiClient.fetchPendingInputs(deviceId, deviceSecret)
                for (input in inputs) handleInput(input)
            } catch (_: Exception) {
                // Rede instável é esperado: tenta no próximo ciclo.
            }
            delay(FRAME_INTERVAL_MS)
        }
    }

    /** Desenha o WebView atual num Bitmap e devolve o JPEG. O draw roda na main thread. */
    private fun snapshotJpeg(): ByteArray? {
        val w = frameWidth
        val h = frameHeight
        if (w <= 0 || h <= 0) return null
        val latch = CountDownLatch(1)
        var result: ByteArray? = null
        mainHandler.post {
            try {
                val wv = webView
                if (wv != null && wv.width > 0 && wv.height > 0) {
                    val bmp = Bitmap.createBitmap(wv.width, wv.height, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(bmp)
                    canvas.drawColor(Color.WHITE)
                    wv.draw(canvas)
                    val scaled = if (bmp.width > MAX_FRAME_WIDTH) {
                        val scale = MAX_FRAME_WIDTH.toFloat() / bmp.width
                        Bitmap.createScaledBitmap(
                            bmp,
                            MAX_FRAME_WIDTH,
                            (bmp.height * scale).toInt().coerceAtLeast(1),
                            true,
                        )
                    } else {
                        bmp
                    }
                    val out = ByteArrayOutputStream()
                    scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                    if (scaled !== bmp) scaled.recycle()
                    bmp.recycle()
                    result = out.toByteArray()
                }
            } catch (_: Exception) {
            } finally {
                latch.countDown()
            }
        }
        latch.await(2, TimeUnit.SECONDS)
        return result
    }

    // ---- Injeção de toque (main thread) ----

    private fun dispatchTap(x: Float, y: Float) {
        val wv = webView ?: return
        val t = SystemClock.uptimeMillis()
        wv.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0))
        wv.dispatchTouchEvent(MotionEvent.obtain(t, t + 50, MotionEvent.ACTION_UP, x, y, 0))
    }

    private fun dispatchSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        val wv = webView ?: return
        val down = SystemClock.uptimeMillis()
        val dur = durationMs.coerceIn(50L, 3000L)
        wv.dispatchTouchEvent(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x1, y1, 0))
        val steps = 8
        for (i in 1..steps) {
            val t = down + dur * i / steps
            val mx = x1 + (x2 - x1) * i / steps
            val my = y1 + (y2 - y1) * i / steps
            wv.dispatchTouchEvent(MotionEvent.obtain(down, t, MotionEvent.ACTION_MOVE, mx, my, 0))
        }
        wv.dispatchTouchEvent(MotionEvent.obtain(down, down + dur, MotionEvent.ACTION_UP, x2, y2, 0))
    }

    private fun typeIntoFocused(text: String) {
        val wv = webView ?: return
        val js = "(function(){var e=document.activeElement; if(e){ try{e.value=" +
            JSONObject.quote(text) +
            ";}catch(x){} e.dispatchEvent(new Event('input',{bubbles:true}));" +
            " e.dispatchEvent(new Event('change',{bubbles:true}));}})();"
        wv.evaluateJavascript(js, null)
    }

    private fun normalizeUrl(raw: String): String {
        val t = raw.trim()
        return if (t.startsWith("http://") || t.startsWith("https://") || t.startsWith("about:")) {
            t
        } else {
            "https://$t"
        }
    }

    private fun acquireWakeLock() {
        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "meucelular:browser")
            wl.setReferenceCounted(false)
            wl.acquire(30 * 60 * 1000L)
            wakeLock = wl
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    companion object {
        private const val FRAME_INTERVAL_MS = 500L
        private const val JPEG_QUALITY = 40
        private const val MAX_FRAME_WIDTH = 480
        private const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    }
}
