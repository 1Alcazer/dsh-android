package com.dsh.native_

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.IBinder
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import com.dsh.native_.engine.AgentEngine
import com.dsh.native_.engine.AgentListener
import com.dsh.native_.engine.EngineConfig
import com.dsh.native_.service.AgentService
import com.dsh.native_.service.DaemonService
import com.dsh.native_.service.SafBridge
import com.dsh.native_.tools.BashTool
import com.dsh.native_.tools.DeviceTools
import com.dsh.native_.tools.TurboTools
import com.dsh.native_.ui.WebBridge
import com.dsh.native_.util.SystemPrompt
import org.json.JSONObject

/**
 * Main Activity for DSH Native Android 0.1.3.
 * Hardware-accelerated edge-to-edge WebView host wired directly to C JNI ShellPool,
 * AgentEngine, TurboTools, ElevationManager, and SAF.
 */
class MainActivity : Activity() {

    companion object {
        private const val REQ_PERMISSIONS = 1001
        private const val REQ_SAF_TREE = 1002
        private const val REQ_FILE_CHOOSER = 1004
    }

    private lateinit var webView: WebView
    private lateinit var engine: AgentEngine
    private lateinit var webBridge: WebBridge
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var nativeServerPort: Int = 0

    private var agentService: AgentService? = null
    private var serviceBound = false
    private var backPressedTime: Long = 0

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? AgentService.LocalBinder
            agentService = binder?.getService()
            serviceBound = true
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            agentService = null
            serviceBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
        window.statusBarColor = 0xFF0D1117.toInt()
        window.navigationBarColor = 0xFF0D1117.toInt()

        val app = application as DshApplication
        val registry = app.toolRegistry
        val shellPool = app.shellPool
        val elevation = app.elevationManager

        engine = AgentEngine()

        // Register all native + low-tool-call-rate + near-root tools once
        BashTool.register(registry, shellPool)
        TurboTools.register(registry, shellPool, app.workspaceDir)
        DeviceTools.register(registry, elevation, this)

        for (tool in registry.getRegisteredTools()) {
            engine.registerTool(tool) { args ->
                registry.execute(tool.name, args.toString()).output
            }
        }

        val defaultConfig = EngineConfig(
            apiUrl = "https://api.deepseek.com/v1/chat/completions",
            apiKey = "",
            model = "deepseek-chat",
            maxTokens = 8192,
            temperature = 0.0,
            systemPrompt = SystemPrompt.getDefault(getDeviceInfoString(app), app.pluginManager.getSystemPromptExtensions()),
            demoMode = true,
            effortMode = "turbo"
        )
        engine.configure(defaultConfig)

        val rootLayout = FrameLayout(this).apply {
            setBackgroundColor(0xFF0D1117.toInt())
        }
        webView = WebView(this).apply {
            setBackgroundColor(0xFF0D1117.toInt())
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        rootLayout.addView(webView)
        applyEdgeToEdgeInsets(rootLayout)
        setContentView(rootLayout)

        setupWebView()

        webBridge = WebBridge(
            engine = engine,
            sessionManager = app.sessionManager,
            toolRegistry = registry,
            shellPool = shellPool,
            elevation = elevation,
            pluginManager = app.pluginManager,
            workspaceDir = app.workspaceDir,
            context = this,
            onPickSafFolder = { launchSafFolderPicker() }
        )
        webBridge.attachWebView(webView)
        webView.addJavascriptInterface(webBridge, "DSH")
        webView.addJavascriptInterface(object {
            @JavascriptInterface
            fun openInBrowser(url: String) {
                runOnUiThread {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                }
            }

            @JavascriptInterface
            fun getServerPort(): Int = nativeServerPort
        }, "DSH_HOST")

        engine.setListener(object : AgentListener {
            override fun onStreamToken(token: String) {
                webBridge.pushEvent("stream_token", token)
            }
            override fun onReasoningToken(token: String) {
                webBridge.pushEvent("reasoning_token", token)
            }
            override fun onToolCallStart(name: String, id: String) {
                val payload = JSONObject().put("name", name).put("id", id).toString()
                webBridge.pushEvent("tool_call_start", payload)
                agentService?.updateStatus(AgentService.STATUS_TOOL, name)
            }
            override fun onToolCallResult(id: String, result: String, success: Boolean) {
                val truncated = if (result.length > 10_000) result.take(10_000) + "...(truncated)" else result
                val payload = JSONObject()
                    .put("id", id)
                    .put("result", truncated)
                    .put("success", success)
                    .toString()
                webBridge.pushEvent("tool_call_result", payload)
            }
            override fun onTurnComplete(response: String) {
                val usage = engine.getTokenUsage()
                val payload = JSONObject()
                    .put("content", response)
                    .put("promptTokens", usage.lastPromptTokens)
                    .put("completionTokens", usage.lastCompletionTokens)
                    .put("totalTokens", usage.totalTokens)
                    .toString()
                webBridge.pushEvent("turn_complete", payload)
                webBridge.pushEvent("status_change", "idle")
                webBridge.persistCurrentSession()
                agentService?.updateStatus(AgentService.STATUS_READY, "Agent is ready")
            }
            override fun onError(error: String) {
                webBridge.pushEvent("error", error)
                webBridge.pushEvent("status_change", "idle")
                agentService?.updateStatus("Error", error)
            }
        })

        com.dsh.native_.shell.WorkstationInstaller.ensureInstalled(this)

        if (com.dsh.native_.shell.NativeCore.isNativeLoaded) {
            runCatching {
                com.dsh.native_.shell.NativeCore.nativeSetLibDir(applicationInfo.nativeLibraryDir)
            }
            nativeServerPort = runCatching {
                com.dsh.native_.shell.NativeCore.nativeServerStart(
                    "127.0.0.1",
                    0,
                    app.workspaceDir.absolutePath,
                    filesDir.absolutePath
                )
            }.getOrDefault(-1)
        }
        if (nativeServerPort > 0) {
            webView.loadUrl("http://127.0.0.1:$nativeServerPort/")
        } else {
            webView.loadUrl("file:///android_asset/web/index.html")
        }
        startServices()
        requestStartupPermissions()
        handleIntent(intent)
    }

    private fun applyEdgeToEdgeInsets(root: View) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT_WATCH) {
            root.setOnApplyWindowInsetsListener { v, insets ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val bars = insets.getInsets(
                        android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.ime()
                    )
                    v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                } else {
                    @Suppress("DEPRECATION")
                    v.setPadding(
                        insets.systemWindowInsetLeft,
                        insets.systemWindowInsetTop,
                        insets.systemWindowInsetRight,
                        insets.systemWindowInsetBottom
                    )
                }
                insets
            }
            root.requestApplyInsets()
        }
    }

    @Suppress("SetJavaScriptEnabled")
    private fun setupWebView() {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            databaseEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(false)
            builtInZoomControls = false
            textZoom = 100
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                if (url.startsWith("file://") || url.startsWith("http://localhost") || url.startsWith("http://127.0.0.1")) {
                    return false
                }
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                webBridge.onPageReady()
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                android.util.Log.d("DSH-WebView", "${consoleMessage?.message()} [${consoleMessage?.lineNumber()}]")
                return true
            }

            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
                result?.confirm()
                return true
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
                val chooser = Intent.createChooser(intent, "Upload file(s) to DSH")
                return runCatching {
                    startActivityForResult(chooser, REQ_FILE_CHOOSER)
                    true
                }.getOrElse {
                    this@MainActivity.filePathCallback = null
                    false
                }
            }
        }
    }

    private fun startServices() {
        val serviceIntent = Intent(this, AgentService::class.java)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent)
            else startService(serviceIntent)
            bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE)
        }
        DaemonService.ensureStarted(this)
    }

    private fun requestStartupPermissions() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), REQ_PERMISSIONS)
        }
    }

    private fun launchSafFolderPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
        }
        runCatching { startActivityForResult(intent, REQ_SAF_TREE) }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_FILE_CHOOSER) {
            val cb = filePathCallback
            filePathCallback = null
            if (cb != null) {
                val results: Array<Uri>? = if (resultCode == RESULT_OK && data != null) {
                    val clip = data.clipData
                    if (clip != null && clip.itemCount > 0) {
                        Array(clip.itemCount) { idx -> clip.getItemAt(idx).uri }
                    } else {
                        data.data?.let { arrayOf(it) }
                    }
                } else null
                cb.onReceiveValue(results)
            }
            return
        }
        if (requestCode == REQ_SAF_TREE && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            SafBridge.addPersistedTree(this, uri, data.flags)
            webBridge.pushEvent("elevation_update", (application as DshApplication).elevationManager.getStatusJson().toString())
        }
    }

    private fun handleIntent(intent: Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme == "dsh") {
            when (uri.host) {
                "run" -> uri.getQueryParameter("cmd")?.let { webBridge.pushEvent("deep_link_command", it) }
                "session" -> uri.getQueryParameter("id")?.let { webBridge.switchSession(it) }
            }
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (webView.canGoBack()) {
                webView.goBack()
                return true
            }
            if (System.currentTimeMillis() - backPressedTime < 2000) {
                finish()
                return true
            }
            backPressedTime = System.currentTimeMillis()
            Toast.makeText(this, "Press back again to exit", Toast.LENGTH_SHORT).show()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        webView.restoreState(savedInstanceState)
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
        runCatching {
            val app = application as DshApplication
            app.ioExecutor.execute {
                app.shizukuBridge.refreshBinder()
                webBridge.pushEvent("elevation_update", app.elevationManager.getStatusJson().toString())
            }
        }
    }

    override fun onPause() {
        webView.onPause()
        webBridge.persistCurrentSession()
        super.onPause()
    }

    override fun onDestroy() {
        if (serviceBound) {
            runCatching { unbindService(serviceConnection) }
            serviceBound = false
        }
        webBridge.shutdown()
        webView.removeJavascriptInterface("DSH")
        webView.destroy()
        super.onDestroy()
    }

    private fun getDeviceInfoString(app: DshApplication): String = buildString {
        append("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ")
        append("ABI=${Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64"}, ")
        append("Privilege=${app.elevationManager.detectHighestTier()}")
    }
}
