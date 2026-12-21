package com.employeeexperience.meucelular

import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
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
 * Única tela visível do app no aparelho. Antes do enrollment, mostra o
 * campo para colar o link/token de ativação (o mesmo link que aparece no
 * painel web, em /instalar/<token>) e chama de verdade
 * POST /api/public/agent/enroll. Depois de ativado, mostra o status e sobe
 * o SessionWatcherService, que é quem roda o navegador do aparelho
 * (WebBrowserController) quando há sessão, mesmo com o app em segundo plano.
 *
 * No modelo "o celular É o navegador" (20/12/2026) NÃO há mais permissão de
 * captura de tela por sessão. A única permissão de sistema que o acesso
 * remoto exige é "aparecer sobre outros apps" (SYSTEM_ALERT_WINDOW), pedida
 * uma vez no enrollment (ver requestOverlayPermissionIfNeeded).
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
        buttonDeactivate = findViewById(R.id.buttonDeactivate)

        buttonActivate.setOnClickListener { onActivateClicked() }
        buttonDeactivate.setOnClickListener { onDeactivateClicked() }

        renderEnrollmentState()
        requestNotificationPermissionIfNeeded()

        if (deviceStore.isEnrolled) {
            startSessionWatcher()
            requestOverlayPermissionIfNeeded()
        }

        handleActivationDeepLink(intent)
    }

    /**
     * A página /instalar/<token> copia o link de ativação para a área de
     * transferência quando a pessoa toca em "Baixar". Ao abrir o app pela
     * primeira vez, o link já está lá: preenchemos o campo sozinho, para a
     * pessoa só tocar em "Ativar". Só funciona com o app em primeiro plano
     * (Android 10+ não deixa app em segundo plano ler a área de transferência),
     * por isso é feito no foco da janela e não no onCreate.
     */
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
            // Área de transferência indisponível: a pessoa ainda pode colar o
            // link à mão no campo.
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleActivationDeepLink(intent)
    }

    /**
     * Trata "meucelular://ativar?token=..." (ver AndroidManifest.xml). É o
     * segundo toque do fluxo de 2 toques: a página /instalar/<token> tenta
     * abrir esse link assim que carrega; se o app já estiver instalado,
     * cai aqui direto com o token, sem a pessoa precisar copiar/colar nada.
     * Se já estiver ativado, ignora silenciosamente (nada a fazer de novo).
     */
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
            textStatus.text = "Aparelho ativado e gerenciado pela empresa. O acesso remoto roda " +
                "em segundo plano; nada do que é acessado aparece nesta tela."
            textSessionStatus.text = "Consultando o painel a cada 15s. Uma sessão é aberta pelo dono no painel."
        } else {
            groupEnroll.visibility = View.VISIBLE
            groupEnrolled.visibility = View.GONE
            textStatus.text = "Este aparelho ainda não foi ativado."
        }
    }

    /**
     * Aceita tanto o link completo (https://.../instalar/TOKEN) quanto só o
     * token colado. Corta no primeiro caractere que não pode fazer parte do
     * token (query string, barra final, espaço, texto colado junto).
     */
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

    /**
     * No modelo "o celular É o navegador" o app NÃO pede mais Device Admin /
     * "dono do aparelho" (decisão de 21/12/2026, ver roadmap.md): aquele fluxo
     * era o maior gatilho de alerta de stalkerware do Play Store e, num
     * aparelho já em uso, nem conseguia ser concedido. Comandos administrativos
     * (bloquear/reiniciar/apagar) voltarão depois só pelo caminho correto de
     * Android Enterprise. A ativação aqui é só: trocar o token pelo segredo do
     * aparelho e subir o serviço do agente.
     */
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
                // O navegador do aparelho roda numa janela de sobreposição, que
                // exige a permissão "aparecer sobre outros apps". Pedimos já no
                // enrollment, uma única vez.
                requestOverlayPermissionIfNeeded()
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

    /**
     * Tenta ativar até 3 vezes quando é falha de rede (internet do celular
     * oscilando, DNS que não respondeu na hora). Erro de regra do servidor
     * (token inválido, aparelho já ativado...) não é repetido: é o mesmo
     * resultado todas as vezes. Roda fora da thread principal.
     */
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

    /**
     * O navegador do aparelho é um WebView numa janela de sobreposição
     * (TYPE_APPLICATION_OVERLAY), que no Android 6+ exige a permissão especial
     * "aparecer sobre outros apps" (SYSTEM_ALERT_WINDOW). Sem ela, o
     * WebBrowserController não consegue montar a janela e nenhum frame é
     * enviado. Não há diálogo de runtime para essa permissão: o caminho
     * documentado é abrir a tela ACTION_MANAGE_OVERLAY_PERMISSION e a pessoa
     * liga a chave. Só pedimos se ainda não estiver concedida.
     */
    private fun requestOverlayPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        if (Settings.canDrawOverlays(this)) return
        AlertDialog.Builder(this)
            .setTitle("Falta uma permissão")
            .setMessage(
                "Para o acesso remoto funcionar, o app precisa da permissão \"Aparecer sobre " +
                    "outros apps\". Vamos abrir essa tela — ligue a chave para \"Gestão " +
                    "Corporativa\" e volte.",
            )
            .setPositiveButton("Abrir") { _, _ -> openOverlaySettings() }
            .setNegativeButton("Agora não", null)
            .show()
    }

    /** Abre a tela do sistema onde se concede "aparecer sobre outros apps". */
    private fun openOverlaySettings() {
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.fromParts("package", packageName, null),
            )
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(
                this,
                "Abra manualmente: Configurações > Apps > acesso especial > Aparecer sobre outros apps.",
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
        // Android 13+ exige permissão explícita para mostrar notificações -
        // sem ela, o aviso de sessão ativa (o mecanismo de consentimento
        // visível) não apareceria, então pedimos já na primeira tela.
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
    }
}
