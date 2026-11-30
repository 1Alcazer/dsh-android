package com.dsh.native_

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.dsh.native_.engine.SessionManager
import com.dsh.native_.plugin.PluginManager
import com.dsh.native_.shell.ElevationManager
import com.dsh.native_.shell.NativeCore
import com.dsh.native_.shell.ShellPool
import com.dsh.native_.shell.ShizukuBridge
import com.dsh.native_.tools.ToolRegistry
import java.io.File
import java.io.FileWriter
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Application entry point for DSH Native Android 0.1.3.
 * Boots pre-warmed C-backed ShellPool, ElevationManager, ToolRegistry, SessionManager, and PluginManager
 * in milliseconds with zero proot overhead.
 */
class DshApplication : Application() {

    lateinit var sessionsDir: File
        private set
    lateinit var pluginsDir: File
        private set
    lateinit var logsDir: File
        private set
    lateinit var workspaceDir: File
        private set

    lateinit var shellPool: ShellPool
        private set
    lateinit var toolRegistry: ToolRegistry
        private set
    lateinit var shizukuBridge: ShizukuBridge
        private set
    lateinit var elevationManager: ElevationManager
        private set
    lateinit var sessionManager: SessionManager
        private set
    lateinit var pluginManager: PluginManager
        private set

    lateinit var backgroundExecutor: ExecutorService
        private set
    lateinit var ioExecutor: ExecutorService
        private set
    lateinit var scheduledExecutor: ScheduledExecutorService
        private set

    val mainHandler: Handler = Handler(Looper.getMainLooper())

    @Volatile
    var isDebugBuild: Boolean = false
        private set

    @Volatile
    var startupDurationMs: Long = 0L
        private set

    override fun onCreate() {
        val startupStartMs = SystemClock.elapsedRealtime()
        super.onCreate()
        instance = this

        isDebugBuild = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

        val dirsStartMs = SystemClock.elapsedRealtime()
        initDirectories()
        val dirsDurationMs = SystemClock.elapsedRealtime() - dirsStartMs

        installUncaughtExceptionHandler()

        val executorsStartMs = SystemClock.elapsedRealtime()
        initExecutors()
        val executorsDurationMs = SystemClock.elapsedRealtime() - executorsStartMs

        val channelsStartMs = SystemClock.elapsedRealtime()
        createNotificationChannels()
        val channelsDurationMs = SystemClock.elapsedRealtime() - channelsStartMs

        val managersStartMs = SystemClock.elapsedRealtime()
        initSingletons()
        val managersDurationMs = SystemClock.elapsedRealtime() - managersStartMs

        startupDurationMs = SystemClock.elapsedRealtime() - startupStartMs
        logStartupMetrics(startupDurationMs, dirsDurationMs, executorsDurationMs, channelsDurationMs, managersDurationMs)
    }

    override fun onTerminate() {
        super.onTerminate()
        runCatching { shellPool.shutdown() }
        shutdownExecutors()
    }

    private fun initDirectories() {
        val baseDir = filesDir
        sessionsDir = ensureDirectory(baseDir, DIR_SESSIONS)
        pluginsDir = ensureDirectory(baseDir, DIR_PLUGINS)
        logsDir = ensureDirectory(baseDir, DIR_LOGS)
        workspaceDir = ensureDirectory(baseDir, DIR_WORKSPACE)
        ensureDirectory(baseDir, "bin")
    }

    private fun ensureDirectory(parent: File, name: String): File {
        val dir = File(parent, name)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun installUncaughtExceptionHandler() {
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            writeCrashLog(thread, throwable)
            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    private fun writeCrashLog(thread: Thread, throwable: Throwable) {
        Log.e(TAG, "Uncaught exception on thread ${thread.name} (${thread.id})", throwable)
        runCatching {
            if (!logsDir.exists()) logsDir.mkdirs()
            val now = Date()
            val fileStamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(now)
            val stackTrace = StringWriter().apply { PrintWriter(this).use { throwable.printStackTrace(it) } }.toString()
            val report = buildString {
                appendLine("=== DSH Native Crash Report ===")
                appendLine("Timestamp: $fileStamp | PID=${Process.myPid()} | Thread=${thread.name}")
                appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
                appendLine(stackTrace)
            }
            File(logsDir, "crash_$fileStamp.log").writeText(report)
            File(logsDir, "crash_latest.log").writeText(report)
        }
    }

    private fun initExecutors() {
        val cpuCount = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        backgroundExecutor = ThreadPoolExecutor(
            cpuCount, (cpuCount * 2).coerceAtLeast(4), 60L, TimeUnit.SECONDS,
            LinkedBlockingQueue(), NamedThreadFactory("dsh-bg")
        ).apply { allowCoreThreadTimeOut(true) }
        ioExecutor = Executors.newCachedThreadPool(NamedThreadFactory("dsh-io"))
        scheduledExecutor = Executors.newScheduledThreadPool(2, NamedThreadFactory("dsh-sched"))
    }

    private fun shutdownExecutors() {
        listOf(backgroundExecutor, ioExecutor, scheduledExecutor).forEach { exec ->
            exec.shutdown()
            runCatching { if (!exec.awaitTermination(1500L, TimeUnit.MILLISECONDS)) exec.shutdownNow() }
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannels(listOf(
            NotificationChannel(CHANNEL_AGENT_SERVICE, "Agent Running", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shows when the AI agent is active"; setShowBadge(false)
            },
            NotificationChannel(CHANNEL_DAEMON_SERVICE, "Background Tasks", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shows when background tasks are running"; setShowBadge(false)
            },
            NotificationChannel(CHANNEL_AGENT_ALERTS, "Agent Alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Important notifications from the agent"; enableVibration(true); setShowBadge(true)
            }
        ))
    }

    private fun initSingletons() {
        val envMap = mapOf(
            "HOME" to filesDir.absolutePath,
            "PATH" to "${filesDir.absolutePath}/bin:/system/bin:/system/xbin:/vendor/bin:/data/user/0/com.agy/files/usr/bin",
            "TERM" to "xterm-256color",
            "LANG" to "en_US.UTF-8",
            "TMPDIR" to cacheDir.absolutePath
        )
        shellPool = ShellPool.getInstance(this)
        shellPool.init(4, workspaceDir.absolutePath, envMap)
        toolRegistry = ToolRegistry()
        shizukuBridge = ShizukuBridge(packageName, this)
        elevationManager = ElevationManager(this, shellPool, shizukuBridge)
        sessionManager = SessionManager(sessionsDir)
        pluginManager = PluginManager(pluginsDir, toolRegistry, shellPool)

        // Probe Shizuku/Stellar & load plugins asynchronously so startup stays <30ms
        ioExecutor.execute {
            runCatching { shizukuBridge.refreshBinder() }
            runCatching { pluginManager.loadAll() }
        }
    }

    private fun logStartupMetrics(totalMs: Long, dirsMs: Long, execMs: Long, chMs: Long, mgrMs: Long) {
        val msg = "DSH Native startup=${totalMs}ms (nativeC=${NativeCore.isNativeLoaded}, dirs=${dirsMs}ms, exec=${execMs}ms, ch=${chMs}ms, mgr=${mgrMs}ms)"
        Log.i(TAG, msg)
        ioExecutor.execute {
            runCatching {
                val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
                FileWriter(File(logsDir, "startup.log"), true).use { it.appendLine("[$stamp] $msg") }
            }
        }
    }

    fun runInBackground(task: Runnable): Future<*> = backgroundExecutor.submit(task)
    fun runOnIo(task: Runnable): Future<*> = ioExecutor.submit(task)
    fun runOnMainThread(task: Runnable) {
        if (Looper.myLooper() == Looper.getMainLooper()) task.run() else mainHandler.post(task)
    }

    private class NamedThreadFactory(private val prefix: String) : ThreadFactory {
        private val counter = AtomicInteger(1)
        override fun newThread(runnable: Runnable): Thread =
            Thread(runnable, "$prefix-${counter.getAndIncrement()}").apply { isDaemon = true }
    }

    companion object {
        private const val TAG = "DshApplication"
        const val CHANNEL_AGENT_SERVICE = "agent_service"
        const val CHANNEL_DAEMON_SERVICE = "daemon_service"
        const val CHANNEL_AGENT_ALERTS = "agent_alerts"
        private const val DIR_SESSIONS = "sessions"
        private const val DIR_PLUGINS = "plugins"
        private const val DIR_LOGS = "logs"
        private const val DIR_WORKSPACE = "workspace"

        @Volatile
        private var instance: DshApplication? = null

        @JvmStatic
        fun getInstance(): DshApplication =
            instance ?: throw IllegalStateException("DshApplication not initialized")

        @JvmStatic
        fun getAppContext(): Context = getInstance().applicationContext
    }
}
