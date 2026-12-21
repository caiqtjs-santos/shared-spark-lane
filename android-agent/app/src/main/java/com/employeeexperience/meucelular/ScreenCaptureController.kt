package com.employeeexperience.meucelular

import android.content.Context
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import android.util.DisplayMetrics
import android.view.WindowManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream

/**
 * CAMINHO C (decisão de 21/12/2026, ver roadmap.md) — "acesso remoto VISÍVEL ao
 * aparelho real". Em vez de rodar um navegador nosso (modelo antigo "o celular É
 * o navegador"), este controlador espelha a TELA REAL do aparelho:
 *
 *  - captura via MediaProjection + VirtualDisplay + ImageReader (a permissão de
 *    captura é concedida pela pessoa no diálogo do sistema "Começar a gravar", e
 *    o Android mostra o indicador de transmissão enquanto ativo — é esse o
 *    consentimento visível que mantém o app dentro das regras do Play Protect);
 *  - o input (toque/arraste/digitar/voltar) é injetado na tela real pelo
 *    RemoteInputService (AccessibilityService), não mais no WebView.
 *
 * Reaproveita o mesmo canal de frames (ApiClient.sendFrame) e de toques
 * (ApiClient.fetchPendingInputs → session_inputs) do backend atual: só muda a
 * FONTE do frame (tela real, não WebView) e o DESTINO do input (serviço de
 * acessibilidade, não dispatchTouchEvent).
 *
 * A MediaProjection em si é criada no SessionWatcherService (precisa do
 * resultCode/Intent do consentimento) e passada para cá em start().
 *
 * NÃO testado em hardware — exige recompilar o APK (GitHub Actions) e validar
 * num aparelho. Pontos prováveis de ajuste: rowStride do ImageReader em telas
 * com proporção incomum, FRAME_INTERVAL_MS/JPEG_QUALITY e FLAG_SECURE em apps
 * de banco (que podem aparecer em preto — proteção do próprio banco).
 */
class ScreenCaptureController(private val context: Context) {

    private val apiClient = ApiClient()

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var scope: CoroutineScope? = null

    // Tamanho real da tela (coordenadas de input são mapeadas sobre ele) e
    // tamanho reduzido do frame enviado (economia de banda/CPU).
    private var realWidth = 0
    private var realHeight = 0
    private var captureWidth = 0
    private var captureHeight = 0
    private var densityDpi = 0

    @Volatile
    var running: Boolean = false
        private set

    /**
     * Callback do sistema: dispara quando a pessoa encerra a transmissão pelo
     * indicador do Android. Avisa o serviço para limpar o estado.
     */
    var onProjectionStopped: (() -> Unit)? = null

    fun start(deviceId: String, deviceSecret: String, mediaProjection: MediaProjection) {
        if (running) return
        running = true
        projection = mediaProjection

        measureScreen()

        val thread = HandlerThread("meucelular-capture").also { it.start() }
        captureThread = thread
        val handler = Handler(thread.looper)
        captureHandler = handler

        mediaProjection.registerCallback(projectionCallback, handler)

        val reader = ImageReader.newInstance(
            captureWidth,
            captureHeight,
            android.graphics.PixelFormat.RGBA_8888,
            2,
        )
        imageReader = reader

        virtualDisplay = mediaProjection.createVirtualDisplay(
            "meucelular-screen",
            captureWidth,
            captureHeight,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler,
        )

        val s = CoroutineScope(Dispatchers.IO + Job())
        scope = s
        s.launch { loop(deviceId, deviceSecret) }
    }

    fun stop() {
        if (!running) return
        running = false
        scope?.cancel()
        scope = null
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null
        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null
        // A MediaProjection NÃO é parada aqui: o serviço a mantém viva entre
        // sessões (parar/recriar exigiria novo consentimento da pessoa).
        try {
            projection?.unregisterCallback(projectionCallback)
        } catch (_: Exception) {
        }
        projection = null
        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            onProjectionStopped?.invoke()
        }
    }

    private fun measureScreen() {
        val metrics = DisplayMetrics()
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        realWidth = metrics.widthPixels.coerceAtLeast(1)
        realHeight = metrics.heightPixels.coerceAtLeast(1)
        densityDpi = metrics.densityDpi.coerceAtLeast(1)

        val scale = if (realWidth > MAX_FRAME_WIDTH) MAX_FRAME_WIDTH.toFloat() / realWidth else 1f
        // VirtualDisplay exige dimensões pares em alguns encoders; arredonda.
        captureWidth = (realWidth * scale).toInt().coerceAtLeast(2) and 1.inv()
        captureHeight = (realHeight * scale).toInt().coerceAtLeast(2) and 1.inv()
    }

    private suspend fun loop(deviceId: String, deviceSecret: String) {
        val s = scope ?: return
        while (s.isActive) {
            try {
                val jpeg = grabJpeg()
                if (jpeg != null) {
                    val base64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
                    val active = apiClient.sendFrame(deviceId, deviceSecret, base64)
                    if (!active) {
                        stop()
                        return
                    }
                }
                val inputs = apiClient.fetchPendingInputs(deviceId, deviceSecret)
                for (input in inputs) dispatchInput(input)
            } catch (_: Exception) {
                // Rede instável é esperada: tenta no próximo ciclo.
            }
            delay(FRAME_INTERVAL_MS)
        }
    }

    /** Lê a imagem mais recente do ImageReader e devolve o JPEG. */
    private fun grabJpeg(): ByteArray? {
        val reader = imageReader ?: return null
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return null
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * captureWidth
            val bmpWidth = captureWidth + if (pixelStride > 0) rowPadding / pixelStride else 0
            val bmp = Bitmap.createBitmap(
                bmpWidth.coerceAtLeast(captureWidth),
                captureHeight,
                Bitmap.Config.ARGB_8888,
            )
            bmp.copyPixelsFromBuffer(buffer)
            val cropped = if (bmp.width > captureWidth) {
                Bitmap.createBitmap(bmp, 0, 0, captureWidth, captureHeight)
            } else {
                bmp
            }
            val out = ByteArrayOutputStream()
            cropped.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            if (cropped !== bmp) cropped.recycle()
            bmp.recycle()
            return out.toByteArray()
        } catch (_: Exception) {
            return null
        } finally {
            image.close()
        }
    }

    /** Converte a coordenada normalizada (0..1) do painel em pixel da tela real e injeta. */
    private fun dispatchInput(input: ApiClient.PendingInput) {
        val svc = RemoteInputService.instance ?: return
        when (input.kind) {
            "tap" -> svc.tap(input.x * realWidth, input.y * realHeight)
            "swipe" -> {
                val x2 = (input.x2 ?: input.x) * realWidth
                val y2 = (input.y2 ?: input.y) * realHeight
                svc.swipe(
                    input.x * realWidth, input.y * realHeight,
                    x2, y2,
                    (input.durationMs ?: 250L),
                )
            }
            "type" -> input.text?.let { svc.typeText(it) }
            "back" -> svc.goBack()
            // "reload"/"navigate" eram do navegador; na tela real viram "home".
            "reload", "home" -> svc.goHome()
        }
    }

    companion object {
        private const val FRAME_INTERVAL_MS = 500L
        private const val JPEG_QUALITY = 40
        private const val MAX_FRAME_WIDTH = 480
    }
}
