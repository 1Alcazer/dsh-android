package com.dsh.native_.service

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock

/**
 * Foreground service that keeps the DSH agent engine alive in the background so active tool calls
 * and model requests complete even when the user switches apps.
 */
class AgentService : Service() {

    /** Binder exposed to activities for interacting with and observing [AgentService]. */
    inner class LocalBinder : Binder() {
        fun getService(): AgentService = this@AgentService
    }

    /** Contract for binding an AgentEngine instance to push status updates into this service. */
    interface EngineConnection {
        fun registerStatusListener(listener: (status: String, detail: String) -> Unit)
        fun unregisterStatusListener(listener: (status: String, detail: String) -> Unit)
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val statusListeners = mutableSetOf<(String, String) -> Unit>()

    private lateinit var notificationManager: NotificationManager
    private var wakeLock: PowerManager.WakeLock? = null
    private var engineConnection: EngineConnection? = null
    private var previousExceptionHandler: Thread.UncaughtExceptionHandler? = null

    @Volatile private var isStoppingIntentionally = false
    @Volatile var inactivityTimeoutMs: Long = DEFAULT_INACTIVITY_TIMEOUT_MS
        private set

    private var currentStatus: String = STATUS_READY
    private var currentDetail: String = ""

    private val engineCallback: (String, String) -> Unit = { s, d -> mainHandler.post { updateStatus(s, d) } }
    private val inactivityRunnable = Runnable {
        if (currentStatus.equals(STATUS_READY, ignoreCase = true)) stopServiceGracefully()
    }

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW).apply {
                description = CHANNEL_DESCRIPTION
                setShowBadge(false)
            }.let(notificationManager::createNotificationChannel)
        }
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG).apply { setReferenceCounted(false) }
        installCrashRestartHandler()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopServiceGracefully()
            return START_NOT_STICKY
        }
        intent?.getLongExtra(EXTRA_INACTIVITY_TIMEOUT_MS, -1L)?.takeIf { it > 0L }?.let { inactivityTimeoutMs = it }
        isStoppingIntentionally = false
        startForeground(NOTIFICATION_ID, buildNotification(NOTIFICATION_TITLE, formatStatusText(currentStatus, currentDetail), true))
        resetInactivityTimer()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? {
        resetInactivityTimer()
        return binder
    }

    override fun onDestroy() {
        isStoppingIntentionally = true
        mainHandler.removeCallbacks(inactivityRunnable)
        detachEngine()
        releaseWakeLock()
        previousExceptionHandler?.let(Thread::setDefaultUncaughtExceptionHandler)
        previousExceptionHandler = null
        super.onDestroy()
    }

    /** Binds to an [EngineConnection] to receive live status updates from the agent engine. */
    fun bindToEngine(connection: EngineConnection) {
        if (engineConnection === connection) return
        detachEngine()
        engineConnection = connection
        connection.registerStatusListener(engineCallback)
    }

    fun detachEngine() {
        engineConnection?.unregisterStatusListener(engineCallback)
        engineConnection = null
    }

    fun setInactivityTimeout(timeoutMs: Long) {
        if (timeoutMs <= 0L) return
        inactivityTimeoutMs = timeoutMs
        if (currentStatus.equals(STATUS_READY, ignoreCase = true)) resetInactivityTimer()
    }

    fun addStatusListener(listener: (status: String, detail: String) -> Unit) { statusListeners.add(listener) }
    fun removeStatusListener(listener: (status: String, detail: String) -> Unit) { statusListeners.remove(listener) }

    /** Updates engine status, wake lock state, inactivity timer, and foreground notification. */
    fun updateStatus(status: String, detail: String) {
        currentStatus = status
        currentDetail = detail
        val active = status.equals(STATUS_PROCESSING, ignoreCase = true) || status.equals(STATUS_TOOL, ignoreCase = true)
        if (active) {
            mainHandler.removeCallbacks(inactivityRunnable)
            wakeLock?.let { if (!it.isHeld) it.acquire(WAKELOCK_TIMEOUT_MS) }
        } else {
            releaseWakeLock()
            resetInactivityTimer()
        }
        notificationManager.notify(NOTIFICATION_ID, buildNotification(NOTIFICATION_TITLE, formatStatusText(status, detail), true))
        statusListeners.forEach { it(status, detail) }
    }

    /** Builds the foreground notification with the "Stop Agent" pending intent action. */
    fun buildNotification(title: String, text: String, ongoing: Boolean): Notification {
        val stopIntent = Intent(this, AgentService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(this, REQUEST_CODE_STOP, stopIntent, pendingFlags(PendingIntent.FLAG_UPDATE_CURRENT))
        val launchPi = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, REQUEST_CODE_LAUNCH, it, pendingFlags(PendingIntent.FLAG_UPDATE_CURRENT))
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val stopAction = Notification.Action.Builder(
            android.R.drawable.ic_menu_close_clear_cancel, ACTION_LABEL_STOP, stopPi
        ).build()
        return builder.setContentTitle(title).setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_manage).setOngoing(ongoing)
            .setOnlyAlertOnce(true).setContentIntent(launchPi).addAction(stopAction).build()
    }

    private fun formatStatusText(status: String, detail: String): String = when {
        status.equals(STATUS_READY, ignoreCase = true) -> "Agent is ready"
        status.equals(STATUS_PROCESSING, ignoreCase = true) -> "Processing..."
        status.equals(STATUS_TOOL, ignoreCase = true) -> "Executing tool: ${detail.ifBlank { "unknown" }}"
        detail.isNotBlank() -> detail
        else -> "Agent is ready"
    }

    private fun pendingFlags(base: Int): Int =
        base or if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0

    private fun releaseWakeLock() { wakeLock?.let { if (it.isHeld) it.release() } }

    private fun resetInactivityTimer() {
        mainHandler.removeCallbacks(inactivityRunnable)
        mainHandler.postDelayed(inactivityRunnable, inactivityTimeoutMs)
    }

    private fun stopServiceGracefully() {
        isStoppingIntentionally = true
        mainHandler.removeCallbacks(inactivityRunnable)
        releaseWakeLock()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun installCrashRestartHandler() {
        previousExceptionHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            if (!isStoppingIntentionally) {
                val restartIntent = Intent(applicationContext, AgentService::class.java)
                    .putExtra(EXTRA_INACTIVITY_TIMEOUT_MS, inactivityTimeoutMs)
                val flags = pendingFlags(PendingIntent.FLAG_ONE_SHOT)
                val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    PendingIntent.getForegroundService(applicationContext, REQUEST_CODE_RESTART, restartIntent, flags)
                } else {
                    PendingIntent.getService(applicationContext, REQUEST_CODE_RESTART, restartIntent, flags)
                }
                (getSystemService(Context.ALARM_SERVICE) as? AlarmManager)?.set(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + CRASH_RESTART_DELAY_MS, pi
                )
            }
            previousExceptionHandler?.uncaughtException(thread, throwable)
        }
    }

    companion object {
        const val CHANNEL_ID = "dsh_agent_service"
        const val CHANNEL_NAME = "Agent Service"
        const val CHANNEL_DESCRIPTION = "Shows when the AI agent is active"
        const val NOTIFICATION_ID = 1001
        const val NOTIFICATION_TITLE = "DSH Agent"
        const val ACTION_STOP = "com.dsh.native_.service.ACTION_STOP"
        const val EXTRA_INACTIVITY_TIMEOUT_MS = "extra_inactivity_timeout_ms"
        const val STATUS_READY = "ready"
        const val STATUS_PROCESSING = "processing"
        const val STATUS_TOOL = "tool"
        const val DEFAULT_INACTIVITY_TIMEOUT_MS = 5 * 60 * 1000L
        private const val ACTION_LABEL_STOP = "Stop Agent"
        private const val WAKELOCK_TAG = "DSHNative::AgentWakeLock"
        private const val WAKELOCK_TIMEOUT_MS = 10 * 60 * 1000L
        private const val CRASH_RESTART_DELAY_MS = 1500L
        private const val REQUEST_CODE_STOP = 101
        private const val REQUEST_CODE_LAUNCH = 102
        private const val REQUEST_CODE_RESTART = 103
    }
}
