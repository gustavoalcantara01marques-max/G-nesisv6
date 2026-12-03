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
 * Mostra o progresso na notificação (com Pausar/Continuar e Cancelar) e avisa quando cada
 * modelo fica pronto. v8: fica ligado do primeiro ao último pedido da fila.
 */
class GenerationService : Service(), Engine.Listener {

    companion object {
        private const val CH_PROGRESS = "progresso"
        private const val CH_DONE = "pronto"
        private const val ID_PROGRESS = 1
        private const val ID_DONE = 2
        const val ACTION_PAUSE = "com.prompt3d.app.PAUSAR"
        const val ACTION_RESUME = "com.prompt3d.app.CONTINUAR"
        const val ACTION_CANCEL = "com.prompt3d.app.CANCELAR"
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var lastUpdate = 0L
    private var lastPercent = -1
    private var lastPause: String? = null
    private var doneCount = 0
    @Volatile private var stopping = false

    private val nm get() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Engine.init(this)
        Engine.serviceRunning = true
        nm.createNotificationChannel(NotificationChannel(CH_PROGRESS, "Progresso da geração", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_DONE, "Modelo pronto", NotificationManager.IMPORTANCE_DEFAULT))
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Genesis:geracao").apply { acquire(4 * 60 * 60 * 1000L) }
        Engine.addListener(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // botões da notificação
        val act = intent?.action
        if (act == ACTION_PAUSE || act == ACTION_RESUME || act == ACTION_CANCEL) {
            when (act) {
                ACTION_PAUSE -> Engine.pause()
                ACTION_RESUME -> Engine.unpause()
                else -> Engine.cancel()
            }
            // notificação antiga (sem tarefa rodando): não deixa o serviço ligado à toa
            if (!Engine.busy) finishService() else update(true)
            return START_NOT_STICKY
        }
        if (Engine.busy) stopping = false
        Engine.serviceRunning = true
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

    private fun action(act: String, code: Int): PendingIntent = PendingIntent.getService(
        this, code, Intent(this, GenerationService::class.java).setAction(act),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun progressNotification(): Notification {
        val pct = (Engine.progress * 100).toInt()
        val pause = Engine.pauseReason
        val queue = Engine.queueSize
        val last = Engine.logSnapshot().lastOrNull().orEmpty()
        val text = when {
            pause != null -> "${pause.replaceFirstChar { it.uppercase() }} · $pct%"
            else -> "$pct%" + (Engine.remainingText()?.let { " · $it" } ?: "") + " · ${last.take(50)}"
        } + if (queue > 0) " · +$queue na fila" else ""
        val b = Notification.Builder(this, CH_PROGRESS)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("Gênesis: ${Engine.title}")
            .setContentText(text)
            .setProgress(100, pct, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp())
        if (Engine.paused || pause != null) {
            b.addAction(Notification.Action.Builder(null, "Continuar", action(ACTION_RESUME, 11)).build())
        } else {
            b.addAction(Notification.Action.Builder(null, "Pausar", action(ACTION_PAUSE, 10)).build())
        }
        b.addAction(Notification.Action.Builder(null, "Cancelar", action(ACTION_CANCEL, 12)).build())
        return b.build()
    }

    override fun onLog(line: String) = update(false)

    override fun onProgress(p: Float) = update(false)

    private fun update(force: Boolean) {
        if (stopping) return
        val now = System.currentTimeMillis()
        val pct = (Engine.progress * 100).toInt()
        val pause = Engine.pauseReason
        if (!force && now - lastUpdate < 700 && pct == lastPercent && pause == lastPause) return
        lastUpdate = now
        lastPercent = pct
        lastPause = pause
        nm.notify(ID_PROGRESS, progressNotification())
    }

    override fun onState() {
        if (!Engine.busy) finishService() else update(false)
    }

    /** Cada modelo pronto avisa (com o app fechado), mesmo no meio da fila. */
    override fun onJobDone(title: String, outcome: String) {
        if (Engine.activityVisible) return
        val text = when {
            outcome == "pronto" -> "Seu modelo está pronto. Toque para abrir."
            outcome == "cancelado" -> "Geração cancelada."
            else -> "A geração parou: ${outcome.removePrefix("erro: ")}" +
                if (Engine.interrupted() != null) " O que já estava pronto ficou salvo (Retomar)." else ""
        }
        doneCount++
        nm.notify(ID_DONE + doneCount, Notification.Builder(this, CH_DONE)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("Gênesis: $title")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openApp())
            .build())
    }

    private fun finishService() {
        if (stopping) return
        stopping = true
        Engine.serviceRunning = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        Engine.onTrimMemory(level)
    }

    override fun onDestroy() {
        Engine.removeListener(this)
        Engine.serviceRunning = false
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }
}
