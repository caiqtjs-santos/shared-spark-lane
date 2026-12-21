package com.employeeexperience.meucelular

import android.app.Activity
import android.content.ClipboardManager
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Única tela visível do app. Antes do enrollment, mostra o campo para colar o
 * link/token de ativação e chama POST /api/public/agent/enroll. Depois de
 * ativado, mostra o status e o botão "Permitir acesso remoto", que concede as
 * DUAS permissões do CAMINHO C (decisão de 21/12/2026, ver roadmap.md):
 *
 *  1. Captura de tela (MediaProjection) — diálogo do sistema "Começar a
 *     gravar". O Android passa a mostrar o indicador de transmissão: é o
 *     consentimento visível que mantém o app dentro das regras do Play Protect.
 *  2. Acessibilidade (RemoteInputService) — a pessoa liga o serviço em
 *     Configurações > Acessibilidade para permitir o controle (toque/digitação).
 *
 * Não há mais permissão de "aparecer sobre outros apps": o modelo do WebView
 * invisível foi substituído pelo espelhamento da tela real, visível.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var deviceStore: DeviceStore
    private val apiClient = ApiClient()
    private val scope = CoroutineScope(Dispatchers.Main + Job())

    private lateinit var textStatus: TextView
    private lateinit var groupEnroll: View
    private lateinit var groupEnrolled: View
    private lateinit var inputToken: EditText
    private lateinit var buttonActivate: Button
    private lateinit var textSessionStatus: TextView
    private lateinit var buttonGrant: Button
    private lateinit var buttonDeactivate: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        deviceStore = DeviceStore(this)

        textStatus = findViewById(R.id.textStatus)
        groupEnroll = findViewById(R.id.groupEnroll)
        groupEnrolled = findViewById(R.id.groupEnrolled)
        inputToken = findViewById(R.id.inputToken)
        buttonActivate = findViewById(R.id.buttonActivate)
        textSessionStatus = findViewById(R.id.textSessionStatus)
        buttonGrant = findViewById(R.id.buttonGrant)
        buttonDeactivate = findViewById(R.id.buttonDeactivate)

        buttonActivate.setOnClickListener { onActivateClicked() }
        buttonGrant.setOnClickListener { onGrantClicked() }
        buttonDeactivate.setOnClickListener { onDeactivateClicked() }

        renderEnrollmentState()
        requestNotificationPermissionIfNeeded()

        if (deviceStore.isEnrolled) {
            startSessionWatcher()
        }

        handleActivationDeepLink(intent)
    }

    override fun onResume() {
        super.onResume()
        if (deviceStore.isEnrolled) renderEnrollmentState()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) prefillTokenFromClipboard()
    }

    private fun prefillTokenFromClipboard() {
        if (deviceStore.isEnrolled) return
        if (inputToken.text.isNotBlank()) return
        try {
            val clipboard = getSystemService(ClipboardManager::class.java) ?: return
            if (!clipboard.hasPrimaryClip()) return
            val clip = clipboard.primaryClip ?: return
            if (clip.itemCount == 0) return
            val text = clip.getItemAt(0).coerceToText(this)?.toString() ?: return
            if (!text.contains("/instalar/")) return
            val token = extractToken(text)
            if (token.length < 8) return
            inputToken.setText(token)
            textStatus.text = "Link de ativação encontrado. Toque em \"Ativar este aparelho\"."
        } catch (e: Exception) {
            // Área de transferência indisponível: a pessoa cola o link à mão.
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleActivationDeepLink(intent)
    }

    private fun handleActivationDeepLink(intent: Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme != "meucelular" || uri.host != "ativar") return
        val token = uri.getQueryParameter("token") ?: return
        if (deviceStore.isEnrolled) return
        inputToken.setText(token)
        onActivateClicked()
    }

    private fun renderEnrollmentState() {
        if (deviceStore.isEnrolled) {
            groupEnroll.visibility = View.GONE
            groupEnrolled.visibility = View.VISIBLE
            textStatus.text = "Aparelho ativado e gerenciado pela empresa."
            textSessionStatus.text = if (isAccessibilityEnabled()) {
                "Acesso remoto pronto. Toque em \"Permitir acesso remoto\" para iniciar a captura quando o suporte precisar."
            } else {
                "Falta habilitar a Acessibilidade. Toque em \"Permitir acesso remoto\"."
            }
        } else {
            groupEnroll.visibility = View.VISIBLE
            groupEnrolled.visibility = View.GONE
            textStatus.text = "Este aparelho ainda não foi ativado."
        }
    }

    private fun extractToken(input: String): String {
        val trimmed = input.trim()
        val marker = "/instalar/"
        val idx = trimmed.indexOf(marker)
        val raw = if (idx >= 0) trimmed.substring(idx + marker.length) else trimmed
        return raw.takeWhile { it.isLetterOrDigit() || it == '-' || it == '_' }
    }

    private fun onActivateClicked() {
        val token = extractToken(inputToken.text.toString())
        if (token.length < 8) {
            Toast.makeText(this, "Cole o link ou token de ativação completo.", Toast.LENGTH_SHORT).show()
            return
        }
        proceedToEnroll(token)
    }

    private fun proceedToEnroll(token: String) {
        buttonActivate.isEnabled = false
        buttonActivate.text = "Ativando..."

        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { enrollWithRetry(token) }
                deviceStore.deviceId = result.deviceId
                deviceStore.deviceSecret = result.deviceSecret
                Toast.makeText(this@MainActivity, "Aparelho ativado.", Toast.LENGTH_SHORT).show()
                renderEnrollmentState()
                startSessionWatcher()
            } catch (e: Exception) {
                val message = when (e) {
                    is UnknownHostException, is SocketTimeoutException, is ConnectException ->
                        "Sem conexão com o servidor. Confira a internet do celular e toque em " +
                            "\"Ativar este aparelho\" de novo."
                    else -> "Não foi possível ativar: ${e.message}"
                }
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
            } finally {
                buttonActivate.isEnabled = true
                buttonActivate.text = "Ativar este aparelho"
            }
        }
    }

    private fun enrollWithRetry(token: String): ApiClient.EnrollResult {
        var lastError: IOException? = null
        for (attempt in 1..3) {
            try {
                return apiClient.enroll(token, model = Build.MODEL ?: "desconhecido")
            } catch (e: IOException) {
                lastError = e
                if (attempt < 3) Thread.sleep(2_000)
            }
        }
        throw lastError ?: IOException("Sem conexão")
    }

    // ---- CAMINHO C: conceder captura + acessibilidade ----

    /**
     * "Permitir acesso remoto": garante a Acessibilidade (abre as configurações
     * se faltar) e então pede o consentimento de captura de tela. As duas são
     * visíveis e revogáveis pela pessoa.
     */
    private fun onGrantClicked() {
        if (!isAccessibilityEnabled()) {
            AlertDialog.Builder(this)
                .setTitle("Habilitar acessibilidade")
                .setMessage(
                    "Para o suporte controlar a tela (toque e digitação), ligue o serviço " +
                        "\"Gestão Corporativa\" em Acessibilidade. Depois volte e toque de novo " +
                        "em \"Permitir acesso remoto\".",
                )
                .setPositiveButton("Abrir Acessibilidade") { _, _ -> openAccessibilitySettings() }
                .setNegativeButton("Agora não", null)
                .show()
            return
        }
        requestScreenCaptureConsent()
    }

    private fun requestScreenCaptureConsent() {
        try {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            startActivityForResult(mpm.createScreenCaptureIntent(), REQUEST_CODE_CAPTURE)
        } catch (e: Exception) {
            Toast.makeText(this, "Não foi possível pedir a permissão de captura: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CODE_CAPTURE) return
        if (resultCode == Activity.RESULT_OK && data != null) {
            val svc = Intent(this, SessionWatcherService::class.java)
                .putExtra(SessionWatcherService.EXTRA_RESULT_CODE, resultCode)
                .putExtra(SessionWatcherService.EXTRA_RESULT_DATA, data)
            ContextCompat.startForegroundService(this, svc)
            Toast.makeText(
                this,
                "Acesso remoto permitido. Enquanto houver sessão, a tela é compartilhada e o indicador do sistema fica visível.",
                Toast.LENGTH_LONG,
            ).show()
        } else {
            Toast.makeText(this, "Captura de tela não autorizada.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun isAccessibilityEnabled(): Boolean {
        val expected = "$packageName/${RemoteInputService::class.java.name}"
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (e: Exception) {
            Toast.makeText(
                this,
                "Abra manualmente: Configurações > Acessibilidade > Gestão Corporativa.",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun onDeactivateClicked() {
        stopService(Intent(this, SessionWatcherService::class.java))
        deviceStore.clear()
        renderEnrollmentState()
        Toast.makeText(this, "Gestão removida deste aparelho (apenas local, para teste).", Toast.LENGTH_SHORT).show()
    }

    private fun startSessionWatcher() {
        val intent = Intent(this, SessionWatcherService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_CODE_NOTIFICATIONS,
            )
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val REQUEST_CODE_NOTIFICATIONS = 200
        const val REQUEST_CODE_CAPTURE = 201
    }
}
