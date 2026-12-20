package com.employeeexperience.meucelular

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.ClipboardManager
import android.content.ComponentName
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

    private lateinit var enrollmentManager: EnrollmentManager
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

    // Token guardado enquanto aguarda o resultado da tela nativa de "virar
    // dono do aparelho" (ver requestDeviceOwnerProvisioning) - o ativar só
    // continua depois que essa tela volta com sucesso.
    private var pendingEnrollToken: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        enrollmentManager = EnrollmentManager(this)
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

        // Sem isto, o Android bloqueia a permissão de Acessibilidade mais
        // adiante ("Configurações restritas" do Android 13+, exigida para
        // qualquer app instalado por fora da Play Store). Virar "dono do
        // aparelho" tira o app dessa categoria - ver
        // requestDeviceOwnerProvisioning() e DeviceOwnerReceiver. Só é
        // possível enquanto o aparelho não tem nenhuma conta configurada,
        // por isso precisa acontecer logo no primeiro toque em "Ativar",
        // antes de qualquer outra coisa.
        if (!isDeviceOwner() && canTryDeviceOwnerProvisioning()) {
            pendingEnrollToken = token
            buttonActivate.isEnabled = false
            buttonActivate.text = "Confirmando gestão do aparelho..."
            requestDeviceOwnerProvisioning()
            return
        }

        // Já é dono do aparelho (deviceOwner = true), ou o Android não permite
        // virar agora (aparelho já em uso/configurado): segue direto para a
        // ativação, sem mostrar a tela de sistema "já está configurado".
        proceedToEnroll(token, deviceOwner = isDeviceOwner())
    }

    /**
     * Pergunta ao próprio Android se dá para iniciar o provisionamento de
     * "dono do aparelho" neste momento. Em aparelho que já passou do
     * assistente de configuração o Android responde que não - e antes só
     * descobríamos isso abrindo uma tela de sistema ("O dispositivo já está
     * configurado... contate o administrador de TI") que parecia um erro.
     * Se não for possível saber, tenta o fluxo nativo como antes.
     */
    private fun canTryDeviceOwnerProvisioning(): Boolean {
        return try {
            val dpm = getSystemService(DevicePolicyManager::class.java) ?: return false
            dpm.isProvisioningAllowed(DevicePolicyManager.ACTION_PROVISION_MANAGED_DEVICE)
        } catch (e: Exception) {
            true
        }
    }

    private fun isDeviceOwner(): Boolean {
        val dpm = getSystemService(DevicePolicyManager::class.java)
        return dpm?.isDeviceOwnerApp(packageName) == true
    }

    /**
     * Abre a tela nativa do Android perguntando se este app pode gerenciar
     * o aparelho - é a MESMA tela que aparece hoje no fluxo por QR code
     * (Android Enterprise), só que disparada pelo próprio app já instalado,
     * em vez de durante o assistente de configuração inicial. Documentado
     * pelo próprio Android: https://developer.android.com/work/dpc/build-dpc
     * ("ACTION_PROVISION_MANAGED_DEVICE... if your app is already installed
     * on the device"). Só funciona em aparelho sem nenhuma conta
     * configurada ainda (o mesmo requisito que já vale pro QR).
     */
    private fun requestDeviceOwnerProvisioning() {
        val intent = Intent(DevicePolicyManager.ACTION_PROVISION_MANAGED_DEVICE).apply {
            putExtra(
                DevicePolicyManager.EXTRA_PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME,
                ComponentName(this@MainActivity, DeviceOwnerReceiver::class.java),
            )
        }
        if (intent.resolveActivity(packageManager) != null) {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_CODE_DEVICE_OWNER_PROVISIONING)
        } else {
            // Aparelho não tem o provisionamento nativo disponível nesta
            // ROM - segue sem Device Owner, igual ao caso de aparelho já
            // com conta configurada (ver onActivityResult).
            pendingEnrollToken?.let { proceedToEnroll(it, deviceOwner = false) }
        }
    }

    /**
     * DECISÃO (23/10/2026, ver roadmap.md): aparelho já em uso (com conta
     * configurada) não consegue virar Device Owner de nenhum jeito sem
     * reset de fábrica - é um limite do Android, não de código. Em vez de
     * travar a ativação nesse caso, o enrollment segue mesmo assim, só sem
     * os comandos remotos administrativos (ver `deviceOwner` em
     * ApiClient.enroll e o painel, que esconde esses botões quando
     * `devices.device_owner` é false).
     */
    private fun proceedToEnroll(token: String, deviceOwner: Boolean) {
        buttonActivate.isEnabled = false
        buttonActivate.text = "Ativando..."

        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { enrollWithRetry(token, deviceOwner) }
                deviceStore.deviceId = result.deviceId
                deviceStore.deviceSecret = result.deviceSecret
                Toast.makeText(this@MainActivity, "Aparelho ativado.", Toast.LENGTH_SHORT).show()
                renderEnrollmentState()
                startSessionWatcher()
                // O navegador do aparelho roda numa janela de sobreposição, que
                // exige a permissão "aparecer sobre outros apps". Pedimos já no
                // enrollment, uma única vez — vale tanto para ver quanto para
                // controlar, com ou sem Device Owner.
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
    private fun enrollWithRetry(token: String, deviceOwner: Boolean): ApiClient.EnrollResult {
        var lastError: IOException? = null
        for (attempt in 1..3) {
            try {
                return apiClient.enroll(token, model = Build.MODEL ?: "desconhecido", deviceOwner = deviceOwner)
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

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CODE_DEVICE_OWNER_PROVISIONING) {
            val token = pendingEnrollToken
            pendingEnrollToken = null
            if (token == null) {
                buttonActivate.isEnabled = true
                buttonActivate.text = "Ativar este aparelho"
            } else if (resultCode == Activity.RESULT_OK) {
                proceedToEnroll(token, deviceOwner = true)
            } else {
                // Cancelado/recusado - normalmente porque este aparelho já
                // tinha conta configurada (aparelho já em uso, não um
                // aparelho novo). Não é um erro a ser travado aqui: a
                // ativação segue, só em modo limitado (ver proceedToEnroll).
                Toast.makeText(
                    this,
                    "Este aparelho já tinha conta configurada, então vai ativar sem bloqueio/" +
                        "reinício/apagar remotos - ver e controlar a tela continuam disponíveis.",
                    Toast.LENGTH_LONG,
                ).show()
                proceedToEnroll(token, deviceOwner = false)
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val REQUEST_CODE_NOTIFICATIONS = 200
        const val REQUEST_CODE_DEVICE_OWNER_PROVISIONING = 300
    }
}
