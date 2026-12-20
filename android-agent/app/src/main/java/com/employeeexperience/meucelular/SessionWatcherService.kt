package com.employeeexperience.meucelular

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Serviço único do agente (modelo "o celular É o navegador", decisão de
 * 20/12/2026 — ver roadmap.md). Enquanto o app está enrolled, consulta
 * periodicamente o backend:
 *
 *  - heartbeat (bateria/online);
 *  - sessão ativa: quando o dono abre uma sessão no painel, sobe o
 *    WebBrowserController (WebView invisível que renderiza a web, captura por
 *    draw() e recebe toques) e o derruba quando a sessão fecha;
 *  - comandos do TI (bloquear/reiniciar/apagar), com ou sem sessão.
 *
 * ACESSO SILENCIOSO (decisão do dono): NÃO existe mais a notificação de ALTA
 * prioridade "Toque para liberar a tela" nem o diálogo de MediaProjection por
 * sessão. O que existe é uma única notificação de serviço em primeiro plano,
 * MÍNIMA e silenciosa, exigida pelo Android para um serviço contínuo — não é
 * um pedido de permissão, é só o requisito do sistema. O conteúdo acessado
 * nunca aparece na tela física (o WebView é invisível), então a privacidade
 * local do dono é inerente ao modelo.
 */
class SessionWatcherService : Service() {

    private val scope = CoroutineScope(Dispatchers.IO + Job())
    private lateinit var deviceStore: DeviceStore
    private val apiClient = ApiClient()
    private lateinit var commandExecutor: DeviceCommandExecutor
    private lateinit var browser: WebBrowserController
    private var lastActive: Boolean? = null

    override fun onCreate() {
        super.onCreate()
        deviceStore = DeviceStore(this)
        commandExecutor = DeviceCommandExecutor(this)
        browser = WebBrowserController(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification(active = false))
        scope.launch { pollLoop() }
        return START_STICKY
    }

    private suspend fun pollLoop() {
        while (scope.isActive) {
            val deviceId = deviceStore.deviceId
            val deviceSecret = deviceStore.deviceSecret
            if (deviceId == null || deviceSecret == null) {
                stopSelf()
                return
            }

            try {
                apiClient.heartbeat(deviceId, deviceSecret, readBatteryLevel())
                val session = apiClient.fetchActiveSession(deviceId, deviceSecret)
                onSession(session, deviceId, deviceSecret)
            } catch (e: Exception) {
                // Rede instável é esperado — tenta de novo no próximo ciclo.
            }

            // Comandos do TI em bloco próprio: rodam com ou sem sessão (aparelho
            // perdido = sem sessão aberta) e uma falha acima não impede de buscá-los.
            try {
                val commands = apiClient.fetchPendingCommands(deviceId, deviceSecret)
                for (kind in commands) commandExecutor.execute(kind)
            } catch (e: Exception) {
                // Mesmo tratamento.
            }

            delay(POLL_INTERVAL_MS)
        }
    }

    private fun onSession(session: ApiClient.ActiveSession?, deviceId: String, deviceSecret: String) {
        val active = session != null
        if (active && !browser.running) {
            browser.start(deviceId, deviceSecret, DEFAULT_START_URL)
        } else if (!active && browser.running) {
            browser.stop()
        }
        if (lastActive != active) {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(active))
            lastActive = active
        }
    }

    private fun readBatteryLevel(): Int? {
        val bm = getSystemService(BATTERY_SERVICE) as? BatteryManager ?: return null
        val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        return if (level in 0..100) level else null
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_session),
                NotificationManager.IMPORTANCE_MIN,
            ).apply {
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun openAppIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        return PendingIntent.getActivity(this, 0, intent, flags)
    }

    private fun buildNotification(active: Boolean): Notification {
        ensureChannel()
        val title = if (active) {
            "Acesso remoto em andamento"
        } else {
            "Aparelho gerenciado pela empresa"
        }
        val text = if (active) {
            "Uma sessão de acesso está ativa."
        } else {
            "Ativo em segundo plano."
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(openAppIntent())
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
    }

    override fun onDestroy() {
        try {
            browser.stop()
        } catch (_: Exception) {
        }
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID = "sessao_acesso_remoto"
        const val NOTIFICATION_ID = 1000
        const val POLL_INTERVAL_MS = 15_000L

        /**
         * URL inicial do navegador numa sessão. Página neutra para o primeiro
         * teste do pipeline (frames + toque) sem depender ainda da barra de URL
         * no painel — a navegação por comando chega no próximo incremento.
         */
        const val DEFAULT_START_URL = "https://www.google.com"
    }
}
