package com.employeeexperience.meucelular

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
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
 * Serviço único do agente (CAMINHO C — "acesso remoto VISÍVEL ao aparelho
 * real", decisão de 21/12/2026, ver roadmap.md). Enquanto o app está enrolled:
 *
 *  - heartbeat (bateria/online);
 *  - quando o dono abre uma sessão no painel E a captura de tela foi concedida,
 *    sobe o ScreenCaptureController (MediaProjection → VirtualDisplay →
 *    ImageReader → JPEG) e injeta input pelo RemoteInputService; derruba a
 *    captura quando a sessão fecha.
 *
 * O consentimento de captura (diálogo "Começar a gravar") é concedido pela
 * pessoa no MainActivity, que repassa o resultCode/Intent para este serviço
 * (EXTRA_RESULT_*). A MediaProjection é mantida viva entre sessões; parar e
 * recriar exigiria pedir o consentimento de novo. O Android mostra o indicador
 * de transmissão enquanto a projeção existe — consentimento visível, que é o
 * que mantém o app dentro das regras do Play Protect.
 */
class SessionWatcherService : Service() {

    private val scope = CoroutineScope(Dispatchers.IO + Job())
    private lateinit var deviceStore: DeviceStore
    private val apiClient = ApiClient()
    private lateinit var capture: ScreenCaptureController

    private var projection: MediaProjection? = null
    private var lastActive: Boolean? = null
    private var pollStarted = false

    override fun onCreate() {
        super.onCreate()
        deviceStore = DeviceStore(this)
        capture = ScreenCaptureController(this)
        capture.onProjectionStopped = {
            // A pessoa encerrou a transmissão pelo indicador do sistema.
            projection = null
            try {
                capture.stop()
            } catch (_: Exception) {
            }
            updateNotification(active = false)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode != Int.MIN_VALUE && resultData != null) {
            // Veio do consentimento de captura: precisa estar em foreground com
            // o tipo mediaProjection ANTES de criar a MediaProjection (Android 14).
            startForegroundWith(mediaProjection = true, active = false)
            try {
                val mpm = getSystemService(MediaProjectionManager::class.java)
                projection = mpm.getMediaProjection(resultCode, resultData)
            } catch (_: Exception) {
                projection = null
            }
        } else {
            startForegroundWith(mediaProjection = projection != null, active = lastActive == true)
        }

        if (!pollStarted) {
            pollStarted = true
            scope.launch { pollLoop() }
        }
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
                onSession(session != null, deviceId, deviceSecret)
            } catch (e: Exception) {
                // Rede instável é esperada — tenta de novo no próximo ciclo.
            }

            delay(POLL_INTERVAL_MS)
        }
    }

    private fun onSession(active: Boolean, deviceId: String, deviceSecret: String) {
        val proj = projection
        if (active && proj != null && !capture.running) {
            capture.start(deviceId, deviceSecret, proj)
        } else if (!active && capture.running) {
            capture.stop()
        }
        if (lastActive != active) {
            updateNotification(active)
            lastActive = active
        }
    }

    private fun readBatteryLevel(): Int? {
        val bm = getSystemService(BATTERY_SERVICE) as? BatteryManager ?: return null
        val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        return if (level in 0..100) level else null
    }

    // ---- Notificação / foreground ----

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_session),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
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
        val title = if (active) "Acesso remoto EM ANDAMENTO" else "Aparelho gerenciado pela empresa"
        val text = if (active) {
            "Uma sessão de acesso está ativa agora. Toque para abrir e encerrar."
        } else {
            "Pronto para acesso remoto quando uma sessão for aberta."
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(openAppIntent())
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun startForegroundWith(mediaProjection: Boolean, active: Boolean) {
        val notification = buildNotification(active)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val type = if (mediaProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
            startForeground(NOTIFICATION_ID, notification, type)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(active: Boolean) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(active))
    }

    override fun onDestroy() {
        try {
            capture.stop()
        } catch (_: Exception) {
        }
        try {
            projection?.stop()
        } catch (_: Exception) {
        }
        projection = null
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID = "sessao_acesso_remoto"
        const val NOTIFICATION_ID = 1000
        const val POLL_INTERVAL_MS = 15_000L

        /** Extras com o resultado do consentimento de captura (MainActivity → serviço). */
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
    }
}
