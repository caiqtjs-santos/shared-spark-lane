package com.employeeexperience.meucelular

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * CAMINHO C — injeção de input na TELA REAL do aparelho (decisão de 21/12/2026,
 * ver roadmap.md). Substitui o dispatchTouchEvent no WebView do modelo antigo.
 *
 * O AccessibilityService é o mecanismo sancionado do Android para um app
 * injetar gesto/toque/texto na tela de outros apps. A pessoa HABILITA este
 * serviço uma vez em Configurações > Acessibilidade (o MainActivity leva até
 * lá). É uma permissão visível e revogável — parte do modelo consentido.
 *
 * Limites de fábrica (honestos): o gesto não alcança a tela de bloqueio
 * segura, e o texto só entra no campo que estiver em foco. O ScreenCapture
 * controller mapeia as coordenadas normalizadas do painel para pixels reais e
 * chama os métodos daqui.
 */
class RemoteInputService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Não observamos eventos: o serviço existe só para INJETAR input.
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun tap(x: Float, y: Float) {
        val path = Path().apply { moveTo(x.coerceAtLeast(0f), y.coerceAtLeast(0f)) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, TAP_DURATION_MS)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        val path = Path().apply {
            moveTo(x1.coerceAtLeast(0f), y1.coerceAtLeast(0f))
            lineTo(x2.coerceAtLeast(0f), y2.coerceAtLeast(0f))
        }
        val dur = durationMs.coerceIn(50L, 3000L)
        val stroke = GestureDescription.StrokeDescription(path, 0L, dur)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    /** Escreve no campo de texto em foco (ACTION_SET_TEXT). */
    fun typeText(text: String) {
        val root = rootInActiveWindow ?: return
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun goBack() {
        performGlobalAction(GLOBAL_ACTION_BACK)
    }

    fun goHome() {
        performGlobalAction(GLOBAL_ACTION_HOME)
    }

    companion object {
        @Volatile
        var instance: RemoteInputService? = null
            private set

        private const val TAP_DURATION_MS = 60L
    }
}
