package com.prompt3d.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * Mantém a geração rodando com o app minimizado ou a tela desligada.
 * Mostra o progresso na notificação e avisa quando o modelo fica pronto.
 */
class GenerationService : Service(), Engine.Listener {

    companion object {
        private const val CH_PROGRESS = "progresso"
        private const val CH_DONE = "pronto"
        private const val ID_PROGRESS = 1
        private const val ID_DONE = 2
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var lastUpdate = 0L
    private var lastPercent = -1
    @Volatile private var stopping = false

    private val nm get() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Engine.init(this)
        nm.createNotificationChannel(NotificationChannel(CH_PROGRESS, "Progresso da geração", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_DONE, "Modelo pronto", NotificationManager.IMPORTANCE_DEFAULT))
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Genesis:geracao").apply { acquire(3 * 60 * 60 * 1000L) }
        Engine.addListener(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Engine.busy) stopping = false
        val n = progressNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(ID_PROGRESS, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(ID_PROGRESS, n)
        }
        if (!Engine.busy) finishService()
        return START_NOT_STICKY
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun progressNotification(): Notification {
        val pct = (Engine.progress * 100).toInt()
        val last = Engine.logSnapshot().lastOrNull().orEmpty()
        return Notification.Builder(this, CH_PROGRESS)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("Gênesis: ${Engine.title}")
            .setContentText("$pct% · ${last.take(60)}")
            .setProgress(100, pct, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp())
            .build()
    }

    override fun onLog(line: String) = update(false)

    override fun onProgress(p: Float) = update(false)

    private fun update(force: Boolean) {
        if (stopping) return
        val now = System.currentTimeMillis()
        val pct = (Engine.progress * 100).toInt()
        if (!force && now - lastUpdate < 700 && pct == lastPercent) return
        lastUpdate = now
        lastPercent = pct
        nm.notify(ID_PROGRESS, progressNotification())
    }

    override fun onState() {
        if (!Engine.busy) finishService()
    }

    private fun finishService() {
        if (stopping) return
        stopping = true
        val outcome = Engine.lastOutcome
        if (outcome != null && !Engine.activityVisible) {
            val text = when {
                outcome == "pronto" -> "Seu modelo está pronto. Toque para abrir."
                outcome == "cancelado" -> "Geração cancelada."
                else -> "A geração parou: ${outcome.removePrefix("erro: ")}"
            }
            nm.notify(ID_DONE, Notification.Builder(this, CH_DONE)
                .setSmallIcon(R.drawable.ic_notif)
                .setContentTitle("Gênesis: ${Engine.title}")
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(openApp())
                .build())
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        Engine.removeListener(this)
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }
}
