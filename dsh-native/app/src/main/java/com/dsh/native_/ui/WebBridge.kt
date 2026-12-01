package com.dsh.native_.ui

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.Settings
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.dsh.native_.DshApplication
import com.dsh.native_.engine.AgentEngine
import com.dsh.native_.engine.EngineConfig
import com.dsh.native_.engine.Session
import com.dsh.native_.engine.SessionManager
import com.dsh.native_.plugin.PluginManager
import com.dsh.native_.service.DaemonService
import com.dsh.native_.service.DaemonTask
import com.dsh.native_.service.SafBridge
import com.dsh.native_.shell.ElevationManager
import com.dsh.native_.shell.NativeCore
import com.dsh.native_.shell.PtySession
import com.dsh.native_.shell.ShellPool
import com.dsh.native_.tools.ToolRegistry
import com.dsh.native_.tools.TurboTools
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Full-parity JavaScriptInterface bridge connecting the 5-tab WebView IDE to the
 * native C/Kotlin AgentEngine, ShellPool, PtySession, ElevationManager, Checkpoints,
 * DaemonService, SAF, and PluginManager.
 */
class WebBridge(
    private val engine: AgentEngine,
    private val sessionManager: SessionManager,
    private val toolRegistry: ToolRegistry,
    private val shellPool: ShellPool,
    private val elevation: ElevationManager,
    private val pluginManager: PluginManager,
    private val workspaceDir: File,
    private val context: Context,
    private val onPickSafFolder: () -> Unit
) {
    companion object {
        private const val TAG = "WebBridge"
        private const val BRIDGE_VERSION = "0.1.3"
        private const val PREFS_CONFIG = "dsh_engine_prefs"
    }

    private val stateLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExec: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "dsh-bridge-io").apply { isDaemon = true }
    }
    private val webViewRef = AtomicReference<WeakReference<WebView>?>(null)
    private val pageReady = AtomicBoolean(false)
    private val pendingEvents = ArrayList<Pair<String, String>>()

    @Volatile private var activeSession: Session = sessionManager.getOrCreateActiveSession()
    @Volatile private var ptySession: PtySession? = null

    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS_CONFIG, Context.MODE_PRIVATE)

    init {
        loadPersistedConfig()
        engine.loadMessages(activeSession.messages)
    }

    fun syncToolsFromRegistry() {
        for (tool in toolRegistry.getRegisteredTools()) {
            engine.registerTool(tool) { args ->
                toolRegistry.execute(tool.name, args.toString()).output
            }
        }
    }

    fun attachWebView(webView: WebView?) {
        webViewRef.set(webView?.let { WeakReference(it) })
    }

    fun detachWebView() {
        webViewRef.set(null)
        pageReady.set(false)
    }

    fun onPageReady() {
        syncToolsFromRegistry()
        pageReady.set(true)
        val queued: List<Pair<String, String>>
        synchronized(pendingEvents) {
            queued = pendingEvents.toList()
            pendingEvents.clear()
        }
        queued.forEach { pushEvent(it.first, it.second) }
    }

    fun persistCurrentSession() {
        synchronized(stateLock) {
            activeSession.messages.clear()
            activeSession.messages.addAll(engine.getHistory())
            activeSession.config = engine.getConfig()
            runCatching { sessionManager.saveSession(activeSession) }
        }
    }

    fun shutdown() {
        runCatching { ptySession?.stop() }
        persistCurrentSession()
        ioExec.shutdownNow()
    }

    fun pushEvent(eventType: String, data: String) {
        if (!pageReady.get() || webViewRef.get()?.get() == null) {
            synchronized(pendingEvents) {
                if (pendingEvents.size < 64) pendingEvents.add(eventType to data)
            }
            return
        }

        val safeType = JSONObject.quote(eventType)
        val safeData = JSONObject.quote(data)
        val script = "if (typeof window.onNativeEvent === 'function') { window.onNativeEvent($safeType, $safeData); }"
        val dispatch = Runnable {
            val activeView = webViewRef.get()?.get() ?: return@Runnable
            runCatching { activeView.evaluateJavascript(script, null) }
                .onFailure { Log.e(TAG, "evaluateJavascript failed: $eventType", it) }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) dispatch.run() else mainHandler.post(dispatch)
    }

    private fun loadPersistedConfig() {
        val raw = prefs.getString("config_json", null)
        if (!raw.isNullOrBlank()) {
            runCatching { engine.updateConfigJson(raw) }
        } else {
            val base = engine.getConfig()
            val sessCfg = activeSession.config
            engine.configure(
                sessCfg.copy(
                    systemPrompt = sessCfg.systemPrompt.ifBlank { base.systemPrompt },
                    demoMode = if (sessCfg.apiKey.isBlank()) base.demoMode else sessCfg.demoMode
                )
            )
        }
    }

    private fun savePersistedConfig() {
        prefs.edit().putString("config_json", engine.getConfigJson()).apply()
    }

    // ==================== Chat & Session API ====================

    @JavascriptInterface
    fun sendMessage(text: String): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""
        val requestId = UUID.randomUUID().toString()
        synchronized(stateLock) {
            pushEvent("status_change", "thinking")
            engine.processMessage(trimmed)
        }
        return requestId
    }

    @JavascriptInterface
    fun cancelGeneration(): Boolean {
        engine.cancel()
        pushEvent("status_change", "idle")
        return true
    }

    @JavascriptInterface
    fun getHistory(): String = synchronized(stateLock) { engine.getHistoryJson() }

    @JavascriptInterface
    fun clearHistory(): Boolean = synchronized(stateLock) {
        engine.clearHistory()
        activeSession.messages.clear()
        sessionManager.saveSession(activeSession)
        true
    }

    @JavascriptInterface
    fun getConfig(): String = engine.getConfigJson()

    @JavascriptInterface
    fun saveConfig(json: String): Boolean = runCatching {
        val ok = engine.updateConfigJson(json)
        if (ok) {
            savePersistedConfig()
            activeSession.config = engine.getConfig()
            sessionManager.saveSession(activeSession)
        }
        ok
    }.getOrDefault(false)

    @JavascriptInterface
    fun setConfig(json: String): Boolean = saveConfig(json)

    @JavascriptInterface
    fun setEffortMode(mode: String): Boolean {
        engine.setEffortMode(mode)
        savePersistedConfig()
        return true
    }

    @JavascriptInterface
    fun testConnection(): Boolean {
        ioExec.execute {
            val res = engine.testConnection()
            pushEvent("test_connection_result", res)
        }
        return true
    }

    @JavascriptInterface
    fun listSessions(): String = sessionManager.listSessionsJson()

    @JavascriptInterface
    fun createSession(title: String = ""): String = synchronized(stateLock) {
        persistCurrentSession()
        val name = title.ifBlank { "Session ${sessionManager.listSessions().size + 1}" }
        val s = sessionManager.createSession(engine.getConfig(), name)
        activeSession = s
        engine.loadMessages(emptyList())
        JSONObject().put("id", s.id).put("name", s.title).toString()
    }

    @JavascriptInterface
    fun switchSession(id: String): Boolean = synchronized(stateLock) {
        persistCurrentSession()
        val s = sessionManager.loadSession(id) ?: return false
        sessionManager.setActiveSession(s.id)
        activeSession = s
        engine.loadMessages(s.messages)
        true
    }

    @JavascriptInterface
    fun deleteSession(id: String): Boolean = synchronized(stateLock) {
        if (id == activeSession.id) return false
        sessionManager.deleteSession(id)
    }

    @JavascriptInterface
    fun setSessionTitle(id: String, title: String): Boolean = sessionManager.setSessionTitle(id, title)

    @JavascriptInterface
    fun exportSession(id: String): String = runCatching {
        persistCurrentSession()
        sessionManager.exportSession(id.ifBlank { activeSession.id })
    }.getOrElse { JSONObject().put("error", it.message).toString() }

    @JavascriptInterface
    fun importSession(json: String): Boolean = synchronized(stateLock) {
        runCatching {
            val s = sessionManager.importSession(json)
            sessionManager.setActiveSession(s.id)
            activeSession = s
            engine.loadMessages(s.messages)
            true
        }.getOrDefault(false)
    }

    // ==================== Stats, Benchmark & Device Info ====================

    @JavascriptInterface
    fun getStatsSnapshot(): String {
        val ps = shellPool.getStats()
        val tm = toolRegistry.getMetricsJson()
        val usage = engine.getTokenUsage()
        val app = runCatching { DshApplication.getInstance() }.getOrNull()
        return JSONObject().apply {
            put("shell", JSONObject().apply {
                put("active", ps.activeShells)
                put("idle", ps.availableShells)
                put("total", ps.totalExecutions)
                put("queued", shellPool.getWaiterCount())
                put("avgMs", String.format(Locale.US, "%.2f", ps.avgExecutionTimeMs))
                put("nativeC", NativeCore.isNativeLoaded)
            })
            put("tools", tm)
            put("usage", JSONObject().apply {
                put("prompt", usage.promptTokens)
                put("completion", usage.completionTokens)
                put("total", usage.totalTokens)
                put("turns", usage.turnCount)
            })
            put("elevation", elevation.getStatusJson())
            put("startupMs", app?.startupDurationMs ?: 0L)
        }.toString()
    }

    @JavascriptInterface
    fun runNativeBenchmark(): Boolean {
        ioExec.execute {
            val report = runCatching {
                val iterations = 10
                val t0 = System.nanoTime()
                for (i in 0 until iterations) {
                    shellPool.execute("echo ok_$i", 5000L)
                }
                val shellTotalMs = (System.nanoTime() - t0) / 1_000_000.0
                val avgShellMs = shellTotalMs / iterations

                val g0 = System.nanoTime()
                val treeRes = if (NativeCore.isNativeLoaded) {
                    NativeCore.nativeTree(workspaceDir.absolutePath, 3, 200)
                } else ""
                val treeMs = (System.nanoTime() - g0) / 1_000_000.0

                val p0 = System.nanoTime()
                val parResults = shellPool.executeParallel(listOf("id", "uname -a", "getprop ro.build.version.release", "pwd"))
                val parallelMs = (System.nanoTime() - p0) / 1_000_000.0

                JSONObject().apply {
                    put("nativeCActive", NativeCore.isNativeLoaded)
                    put("avgNativeShellMs", String.format(Locale.US, "%.2f", avgShellMs))
                    put("parallel4CmdsMs", String.format(Locale.US, "%.2f", parallelMs))
                    put("nativeTreeMs", String.format(Locale.US, "%.2f", treeMs))
                    put("treeChars", treeRes.length)
                    put("parallelOk", parResults.all { it.exitCode == 0 })
                    put("activeTier", elevation.detectHighestTier().name)
                }.toString()
            }.getOrElse {
                JSONObject().put("error", it.message ?: "Benchmark failed").toString()
            }
            pushEvent("benchmark_result", report)
        }
        return true
    }

    @JavascriptInterface
    fun getDeviceInfo(): String = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val stat = StatFs(Environment.getDataDirectory().path)
        JSONObject().apply {
            put("manufacturer", Build.MANUFACTURER)
            put("model", Build.MODEL)
            put("androidVersion", Build.VERSION.RELEASE)
            put("sdkInt", Build.VERSION.SDK_INT)
            put("abis", JSONArray(Build.SUPPORTED_ABIS.toList()))
            put("cpuCores", Runtime.getRuntime().availableProcessors())
            put("totalRamMb", memInfo.totalMem / (1024 * 1024))
            put("availRamMb", memInfo.availMem / (1024 * 1024))
            put("availStorageGb", String.format(Locale.US, "%.1f", stat.availableBytes / 1073741824.0))
            put("timezone", TimeZone.getDefault().id)
            put("appVersion", BRIDGE_VERSION)
            put("nativeCoreLoaded", NativeCore.isNativeLoaded)
        }.toString()
    }.getOrElse { "{}" }

    @JavascriptInterface
    fun getVersion(): String = BRIDGE_VERSION

    @JavascriptInterface
    fun getSystemPrompt(): String = engine.getSystemPrompt()

    @JavascriptInterface
    fun setSystemPrompt(prompt: String): Boolean {
        val ok = engine.setSystemPrompt(prompt)
        savePersistedConfig()
        return ok
    }

    // ==================== Interactive PTY Terminal API ====================

    @JavascriptInterface
    fun ptyStart(rows: Int, cols: Int): Boolean {
        ptySession?.stop()
        val session = PtySession(
            workingDir = workspaceDir.absolutePath,
            onOutput = { chunk -> pushEvent("pty_output", chunk) },
            onExit = { pushEvent("pty_exit", "Session exited") }
        )
        ptySession = session
        return session.start(rows, cols)
    }

    @JavascriptInterface
    fun ptyWrite(data: String): Boolean = ptySession?.write(data) == true

    @JavascriptInterface
    fun ptyResize(rows: Int, cols: Int) {
        ptySession?.resize(rows, cols)
    }

    @JavascriptInterface
    fun ptyStop() {
        ptySession?.stop()
        ptySession = null
    }

    // ==================== Near-Root Control Center API ====================

    @JavascriptInterface
    fun getElevationStatus(): String = elevation.getStatusJson().toString()

    @JavascriptInterface
    fun requestShizukuPermission(): Boolean {
        val ok = elevation.shizukuBridge.requestPermission(1001)
        ioExec.execute {
            Thread.sleep(600)
            pushEvent("elevation_update", elevation.getStatusJson().toString())
        }
        return ok
    }

    @JavascriptInterface
    fun bootstrapAdbLoopback(): Boolean {
        ioExec.execute {
            val res = elevation.bootstrapAdbLoopback()
            pushEvent("privileged_cmd_result", JSONObject().apply {
                put("exitCode", res.exitCode)
                put("stdout", res.stdout)
                put("stderr", res.stderr)
            }.toString())
            pushEvent("elevation_update", elevation.getStatusJson().toString())
        }
        return true
    }

    @JavascriptInterface
    fun openAllFilesSettings() {
        mainHandler.post {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val uri = android.net.Uri.parse("package:${context.packageName}")
                    context.startActivity(
                        Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, uri)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            }
        }
    }

    @JavascriptInterface
    fun openShizukuManager(): Boolean {
        val pm = context.packageManager
        val intent = pm.getLaunchIntentForPackage("moe.shizuku.manager")
            ?: pm.getLaunchIntentForPackage("roro.stellar.manager")
            ?: return false
        mainHandler.post {
            runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
        return true
    }

    @JavascriptInterface
    fun pickSafFolder() {
        mainHandler.post { onPickSafFolder() }
    }

    @JavascriptInterface
    fun getSafTrees(): String = JSONArray(SafBridge.listTrees(context)).toString()

    @JavascriptInterface
    fun runPrivilegedCommand(cmd: String): Boolean {
        ioExec.execute {
            val tier = elevation.detectHighestTier().name
            val res = elevation.executeElevated(cmd, 30_000L)
            pushEvent("privileged_cmd_result", JSONObject().apply {
                put("tier", tier)
                put("exitCode", res.exitCode)
                put("stdout", res.stdout)
                put("stderr", res.stderr)
                put("ms", res.executionTimeMs)
            }.toString())
        }
        return true
    }

    @JavascriptInterface
    fun lockScreenNow(): Boolean {
        val res = elevation.executeElevated("input keyevent KEYCODE_SLEEP", 5_000L)
        return res.exitCode == 0
    }

    // ==================== Workspace Files & Checkpoints API ====================

    @JavascriptInterface
    fun listWorkspace(relPath: String): String {
        val clean = relPath.trim('/').replace("..", "")
        val target = if (clean.isEmpty()) workspaceDir else File(workspaceDir, clean)
        if (!target.isDirectory) return "[]"
        val arr = JSONArray()
        target.listFiles()
            ?.filter { it.name != ".dsh_checkpoints" }
            ?.sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() }))
            ?.forEach { f ->
                arr.put(JSONObject().apply {
                    put("name", f.name)
                    put("path", if (clean.isEmpty()) f.name else "$clean/${f.name}")
                    put("isDir", f.isDirectory)
                    put("size", if (f.isFile) f.length() else 0L)
                })
            }
        return arr.toString()
    }

    @JavascriptInterface
    fun readWorkspaceFile(relPath: String): String {
        val clean = relPath.trim('/').replace("..", "")
        val f = File(workspaceDir, clean)
        if (!f.isFile) return "Error: File not found"
        return if (f.length() > 262_144) f.readText(Charsets.UTF_8).take(262_144) + "\n... [truncated]"
        else f.readText(Charsets.UTF_8)
    }

    @JavascriptInterface
    fun createCheckpoint(label: String): String =
        TurboTools.createCheckpoint(workspaceDir, label.ifBlank { "manual" })

    @JavascriptInterface
    fun listCheckpoints(): String = TurboTools.listCheckpoints(workspaceDir).toString()

    @JavascriptInterface
    fun rollbackCheckpoint(id: String): String = TurboTools.rollbackCheckpoint(workspaceDir, id)

    // ==================== Daemon Cron & Plugins API ====================

    @JavascriptInterface
    fun listDaemonTasks(): String =
        JSONArray(DaemonService.listPersistedTasks(context).map { it.toJson() }).toString()

    @JavascriptInterface
    fun addDaemonTask(name: String, command: String, type: String, intervalMs: Long, cronExpr: String): String {
        DaemonService.ensureStarted(context)
        val svc = DaemonService.activeInstance ?: return "Daemon starting, retry in 1s"
        val task = DaemonTask(
            name = name.ifBlank { "Task" },
            command = command,
            type = type.ifBlank { DaemonTask.TYPE_INTERVAL },
            intervalMs = intervalMs.coerceAtLeast(10_000L),
            cronExpr = cronExpr
        )
        return svc.addTask(task)
    }

    @JavascriptInterface
    fun removeDaemonTask(id: String): Boolean = DaemonService.activeInstance?.removeTask(id) == true

    @JavascriptInterface
    fun toggleDaemonTask(id: String, pause: Boolean): Boolean {
        val svc = DaemonService.activeInstance ?: return false
        if (pause) svc.pauseTask(id) else svc.resumeTask(id)
        return true
    }

    @JavascriptInterface
    fun listPlugins(): String {
        val arr = JSONArray()
        for (p in pluginManager.listPlugins()) {
            arr.put(JSONObject().apply {
                put("name", p.name)
                put("version", p.version)
                put("description", p.description)
                put("enabled", p.enabled)
                put("toolCount", p.tools.size)
            })
        }
        return arr.toString()
    }

    @JavascriptInterface
    fun togglePlugin(name: String, enable: Boolean): Boolean {
        val ok = if (enable) pluginManager.enablePlugin(name) else pluginManager.disablePlugin(name)
        if (ok) syncToolsFromRegistry()
        return ok
    }
}
