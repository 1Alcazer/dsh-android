package com.dsh.native_.tools

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import com.dsh.native_.service.DaemonService
import com.dsh.native_.service.DaemonTask
import com.dsh.native_.service.SafBridge
import com.dsh.native_.shell.ElevationManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Native Android device control, UI automation via Shizuku/ADB (`uiautomator` + `input`),
 * SAF cross-app storage, elevated shell execution, and persistent Daemon Cron tools.
 */
object DeviceTools {

    fun register(registry: ToolRegistry, elevation: ElevationManager, context: Context) {
        registerDeviceInfo(registry, elevation, context)
        registerElevatedShell(registry, elevation)
        registerUiAutomate(registry, elevation, context)
        registerAppManager(registry, elevation, context)
        registerSafFiles(registry, context)
        registerDaemonCron(registry, context)
        registerNotification(registry, context)
        registerClipboard(registry, context)
        registerSettingsAccess(registry, elevation, context)
        registerFileManager(registry, elevation)
        registerProcessManager(registry, elevation)
        registerNetwork(registry, elevation)
        registerSystemControl(registry, elevation, context)
    }

    private fun registerDeviceInfo(registry: ToolRegistry, elevation: ElevationManager, context: Context) {
        val params = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject())
        }
        registry.register(
            "device_info",
            "Get device hardware/OS info, RAM, storage, battery, uptime, and active near-root privilege tier status",
            params
        ) { _ ->
            val result = JSONObject()
            result.put("model", Build.MODEL)
            result.put("manufacturer", Build.MANUFACTURER)
            result.put("brand", Build.BRAND)
            result.put("device", Build.DEVICE)
            result.put("android_version", Build.VERSION.RELEASE)
            result.put("api_level", Build.VERSION.SDK_INT)
            result.put("abi", Build.SUPPORTED_ABIS.joinToString(", "))
            result.put("privileges", elevation.getStatusJson())

            runCatching {
                val memInfo = File("/proc/meminfo").readText()
                val totalMatch = Regex("MemTotal:\\s+(\\d+)").find(memInfo)
                val availMatch = Regex("MemAvailable:\\s+(\\d+)").find(memInfo)
                result.put("memory_total_mb", (totalMatch?.groupValues?.get(1)?.toLongOrNull() ?: 0) / 1024)
                result.put("memory_available_mb", (availMatch?.groupValues?.get(1)?.toLongOrNull() ?: 0) / 1024)
            }
            runCatching {
                val stat = StatFs(Environment.getDataDirectory().path)
                result.put("storage_total_gb", String.format("%.1f", stat.totalBytes / 1073741824.0))
                result.put("storage_available_gb", String.format("%.1f", stat.availableBytes / 1073741824.0))
            }
            runCatching {
                val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
                result.put("battery_level", bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1)
            }
            runCatching {
                val uptime = File("/proc/uptime").readText().split(" ")[0].toDoubleOrNull()
                if (uptime != null) {
                    val h = (uptime / 3600).toInt()
                    val m = ((uptime % 3600) / 60).toInt()
                    result.put("uptime", "${h}h ${m}m")
                }
            }
            result.toString(2)
        }
    }

    private fun registerElevatedShell(registry: ToolRegistry, elevation: ElevationManager) {
        val params = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("command", JSONObject().put("type", "string").put("description", "Command to run at highest available privilege (SU / Shizuku / Stellar / ADB Loopback)"))
                put("timeout", JSONObject().put("type", "integer").put("description", "Timeout in ms (default 30000)"))
            })
            put("required", JSONArray().apply { put("command") })
        }
        registry.register(
            "elevated_shell",
            "Execute a command using the highest active near-root privilege tier (Root su > Shizuku/Stellar Binder > Local ADB TCP > rish > Sandbox).",
            params
        ) { args ->
            val cmd = args.optString("command", "").trim()
            if (cmd.isEmpty()) return@register "Error: command required"
            val timeout = args.optLong("timeout", 30_000L).coerceIn(500L, 120_000L)
            val tier = elevation.detectHighestTier()
            val res = elevation.executeElevated(cmd, timeout)
            buildString {
                appendLine("[tier=$tier exit=${res.exitCode} ${res.executionTimeMs}ms]")
                if (res.stdout.isNotEmpty()) appendLine(res.stdout.trimEnd())
                if (res.stderr.isNotEmpty()) appendLine("stderr: ${res.stderr.trimEnd()}")
            }.trimEnd()
        }
    }

    private fun registerUiAutomate(registry: ToolRegistry, elevation: ElevationManager, context: Context) {
        val params = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("action", JSONObject().put("type", "string").put("enum", JSONArray().apply {
                    put("dump_tree"); put("click_text"); put("click_node"); put("input_text")
                    put("scroll"); put("tap"); put("swipe"); put("global_key"); put("screenshot"); put("recent_events")
                }))
                put("text", JSONObject().put("type", "string").put("description", "Text to click or input"))
                put("node_id", JSONObject().put("type", "string").put("description", "Node ID from dump_tree (e.g. n12)"))
                put("direction", JSONObject().put("type", "string").put("description", "forward or backward (for scroll)"))
                put("key", JSONObject().put("type", "string").put("description", "back/home/recents/notifications/quicksettings/lock/screenshot"))
                put("x", JSONObject().put("type", "number")); put("y", JSONObject().put("type", "number"))
                put("x2", JSONObject().put("type", "number")); put("y2", JSONObject().put("type", "number"))
                put("ms", JSONObject().put("type", "integer").put("description", "Gesture duration in ms"))
            })
            put("required", JSONArray().apply { put("action") })
        }
        registry.register(
            "ui_automate",
            "Cross-app UI inspection and automation (dump_tree, click_text, click_node, input_text, scroll, tap, swipe, global_key, screenshot) via elevated Shizuku/ADB/su.",
            params
        ) { args ->
            if (elevation.detectHighestTier() == ElevationManager.Tier.SANDBOX) {
                return@register "Error: Connect Shizuku/Stellar, ADB :5555, rish, or su for cross-app UI automation"
            }
            when (val action = args.getString("action")) {
                "dump_tree" -> elevation.executeElevated("uiautomator dump /data/local/tmp/dsh_ui.xml >/dev/null && cat /data/local/tmp/dsh_ui.xml").stdout.take(24000)
                "click_text" -> {
                    val needle = args.optString("text", "")
                    if (needle.isEmpty()) return@register "Error: text required"
                    clickUiByAttr(elevation, needle)
                }
                "click_node" -> {
                    val nodeId = args.optString("node_id", "")
                    if (nodeId.isEmpty()) return@register "Error: node_id required"
                    clickUiByAttr(elevation, nodeId)
                }
                "input_text" -> {
                    val txt = args.optString("text", "").replace(" ", "%s").replace("'", "")
                    elevation.executeElevated("input text '$txt'").let {
                        if (it.exitCode == 0) "Text injected" else "Error: ${it.stderr}"
                    }
                }
                "scroll" -> {
                    val dir = args.optString("direction", "forward").lowercase()
                    val coords = if (dir == "backward" || dir == "up") "540 500 540 1600 280" else "540 1600 540 500 280"
                    elevation.executeElevated("input swipe $coords").let { "Scrolled $dir (exit=${it.exitCode})" }
                }
                "tap" -> {
                    val x = args.optDouble("x", 0.0).toInt()
                    val y = args.optDouble("y", 0.0).toInt()
                    elevation.executeElevated("input tap $x $y").let { "Tapped ($x,$y) exit=${it.exitCode}" }
                }
                "swipe" -> {
                    val x1 = args.optDouble("x", 0.0).toInt()
                    val y1 = args.optDouble("y", 0.0).toInt()
                    val x2 = args.optDouble("x2", 0.0).toInt()
                    val y2 = args.optDouble("y2", 0.0).toInt()
                    val ms = args.optLong("ms", 280L)
                    elevation.executeElevated("input swipe $x1 $y1 $x2 $y2 $ms").let { "Swiped exit=${it.exitCode}" }
                }
                "global_key" -> {
                    val key = when (args.optString("key", "back").lowercase()) {
                        "home" -> "KEYCODE_HOME"
                        "recents", "app_switch" -> "KEYCODE_APP_SWITCH"
                        "power" -> "KEYCODE_POWER"
                        "lock", "sleep" -> "KEYCODE_SLEEP"
                        "wake" -> "KEYCODE_WAKEUP"
                        "notifications" -> "KEYCODE_NOTIFICATION"
                        else -> "KEYCODE_BACK"
                    }
                    elevation.executeElevated("input keyevent $key").let { "Performed $key (exit=${it.exitCode})" }
                }
                "screenshot" -> {
                    val tmp = "/data/local/tmp/dsh_cap_${System.currentTimeMillis()}.png"
                    val r = elevation.executeElevated("screencap -p $tmp && ls -l $tmp")
                    if (r.exitCode == 0) "Screenshot captured at $tmp\n${r.stdout}" else "Error: ${r.stderr}"
                }
                else -> "Error: Unknown ui_automate action: $action"
            }
        }
    }

    private fun clickUiByAttr(elevation: ElevationManager, needle: String): String {
        val xml = elevation.executeElevated("uiautomator dump /data/local/tmp/dsh_ui.xml >/dev/null && cat /data/local/tmp/dsh_ui.xml").stdout
        val pattern = Regex("""<node\b[^>]*?(?:text|content-desc|resource-id)="[^"]*${Regex.escape(needle)}[^"]*"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"[^>]*>""", RegexOption.IGNORE_CASE)
        val m = pattern.find(xml) ?: return "Error: No UI node matching '$needle'"
        val (x1, y1, x2, y2) = m.destructured
        val cx = (x1.toInt() + x2.toInt()) / 2
        val cy = (y1.toInt() + y2.toInt()) / 2
        val tapRes = elevation.executeElevated("input tap $cx $cy")
        return "Tapped '$needle' at ($cx,$cy) exit=${tapRes.exitCode}"
    }

    private fun registerAppManager(registry: ToolRegistry, elevation: ElevationManager, context: Context) {
        val params = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("action", JSONObject().put("type", "string").put("enum", JSONArray().apply {
                    put("list"); put("info"); put("install"); put("uninstall"); put("start"); put("stop"); put("clear_data"); put("grant_perm")
                }))
                put("package_name", JSONObject().put("type", "string"))
                put("apk_path", JSONObject().put("type", "string"))
                put("permission", JSONObject().put("type", "string"))
                put("activity", JSONObject().put("type", "string"))
            })
            put("required", JSONArray().apply { put("action") })
        }
        registry.register("app_manager", "Manage Android apps: list, info, install (Shizuku/ADB), uninstall, start, stop, clear data, grant permissions", params) { args ->
            val action = args.getString("action")
            val pkgName = args.optString("package_name", "")
            val hasElev = elevation.detectHighestTier() != ElevationManager.Tier.SANDBOX
            when (action) {
                "list" -> {
                    if (hasElev) elevation.executeElevated("pm list packages | sed 's/^package://' | sort").stdout
                    else context.packageManager.getInstalledApplications(0).map { it.packageName }.sorted().joinToString("\n")
                }
                "info" -> {
                    if (pkgName.isEmpty()) "Error: package_name required"
                    else if (hasElev) elevation.executeElevated("dumpsys package $pkgName | head -60").stdout
                    else runCatching {
                        val info = context.packageManager.getPackageInfo(pkgName, 0)
                        JSONObject().apply {
                            put("package", info.packageName)
                            put("version_name", info.versionName)
                            put("version_code", info.longVersionCode)
                        }.toString(2)
                    }.getOrElse { "Error: Package not found: $pkgName" }
                }
                "install" -> {
                    val apk = args.optString("apk_path", "")
                    if (apk.isEmpty()) "Error: apk_path required"
                    else if (hasElev) {
                        val r = elevation.executeElevated("pm install -r '$apk'")
                        if (r.exitCode == 0 && !r.stdout.contains("Failure", true)) "Installed silently: ${r.stdout}"
                        else "Install error: ${r.stdout} ${r.stderr}".trim()
                    } else "Error: Connect Shizuku/ADB/su for APK installation"
                }
                "uninstall" -> if (pkgName.isEmpty()) "Error: package_name required" else if (hasElev) elevation.executeElevated("pm uninstall $pkgName").stdout else "Error: Elevation required"
                "start" -> {
                    if (pkgName.isEmpty()) "Error: package_name required"
                    else {
                        val act = args.optString("activity", "")
                        if (hasElev) {
                            val cmd = if (act.isNotEmpty()) "am start -n $pkgName/$act" else "monkey -p $pkgName -c android.intent.category.LAUNCHER 1"
                            elevation.executeElevated(cmd).stdout
                        } else {
                            val launch = context.packageManager.getLaunchIntentForPackage(pkgName)
                            if (launch != null) { context.startActivity(launch); "Launched $pkgName" }
                            else "Error: No launch intent for $pkgName"
                        }
                    }
                }
                "stop" -> if (pkgName.isEmpty()) "Error: package_name required" else if (hasElev) elevation.executeElevated("am force-stop $pkgName").stdout else "Error: Elevation required"
                "clear_data" -> if (pkgName.isEmpty()) "Error: package_name required" else if (hasElev) elevation.executeElevated("pm clear $pkgName").stdout else "Error: Elevation required"
                "grant_perm" -> {
                    val perm = args.optString("permission", "")
                    if (pkgName.isEmpty() || perm.isEmpty()) "Error: package_name and permission required"
                    else if (hasElev) elevation.executeElevated("pm grant $pkgName $perm").let { if (it.exitCode == 0) "Granted $perm" else "Failed: ${it.stderr}" }
                    else "Error: Shizuku/ADB/su required"
                }
                else -> "Error: Unknown action: $action"
            }
        }
    }

    private fun registerSafFiles(registry: ToolRegistry, context: Context) {
        val params = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("action", JSONObject().put("type", "string").put("enum", JSONArray().apply { put("trees"); put("ls"); put("read"); put("write") }))
                put("tree_uri", JSONObject().put("type", "string").put("description", "URI returned by 'trees' action"))
                put("path", JSONObject().put("type", "string").put("description", "Relative path within granted SAF folder"))
                put("content", JSONObject().put("type", "string").put("description", "Content for write action"))
            })
            put("required", JSONArray().apply { put("action") })
        }
        registry.register("saf_files", "Cross-app file access (e.g. /Android/data) using persisted Android Storage Access Framework grants", params) { args ->
            when (args.getString("action")) {
                "trees" -> JSONArray(SafBridge.listTrees(context)).toString(2)
                "ls" -> SafBridge.listChildren(context, args.optString("tree_uri"), args.optString("path", ""))
                "read" -> SafBridge.readText(context, args.optString("tree_uri"), args.optString("path", ""))
                "write" -> SafBridge.writeText(context, args.optString("tree_uri"), args.optString("path", ""), args.optString("content", ""))
                else -> "Error: Unknown saf_files action"
            }
        }
    }

    private fun registerDaemonCron(registry: ToolRegistry, context: Context) {
        val params = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("action", JSONObject().put("type", "string").put("enum", JSONArray().apply { put("list"); put("add"); put("remove"); put("pause"); put("resume") }))
                put("id", JSONObject().put("type", "string"))
                put("name", JSONObject().put("type", "string"))
                put("command", JSONObject().put("type", "string"))
                put("type", JSONObject().put("type", "string").put("enum", JSONArray().apply { put("once"); put("interval"); put("cron") }))
                put("interval_ms", JSONObject().put("type", "integer"))
                put("cron_expr", JSONObject().put("type", "string"))
            })
            put("required", JSONArray().apply { put("action") })
        }
        registry.register("daemon_cron", "Schedule persistent background commands (once, interval, or cron) that survive app close and device reboot", params) { args ->
            DaemonService.ensureStarted(context)
            val svc = DaemonService.activeInstance
            when (args.getString("action")) {
                "list" -> JSONArray(DaemonService.listPersistedTasks(context).map { it.toJson() }).toString(2)
                "add" -> {
                    val name = args.optString("name", "Task")
                    val cmd = args.optString("command", "")
                    if (cmd.isBlank()) return@register "Error: command required"
                    val task = DaemonTask(
                        name = name,
                        command = cmd,
                        type = args.optString("type", DaemonTask.TYPE_INTERVAL),
                        intervalMs = args.optLong("interval_ms", 60_000L),
                        cronExpr = args.optString("cron_expr", "")
                    )
                    if (svc != null) "Scheduled task id=${svc.addTask(task)}" else "Error: DaemonService starting; retry in 1s"
                }
                "remove" -> if (svc?.removeTask(args.optString("id")) == true) "Removed" else "Error: Not found"
                "pause" -> { svc?.pauseTask(args.optString("id")); "Paused" }
                "resume" -> { svc?.resumeTask(args.optString("id")); "Resumed" }
                else -> "Error: Unknown action"
            }
        }
    }

    private fun registerNotification(registry: ToolRegistry, context: Context) {
        val params = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("title", JSONObject().put("type", "string"))
                put("message", JSONObject().put("type", "string"))
                put("channel", JSONObject().put("type", "string").put("enum", JSONArray().apply { put("alert"); put("info") }))
            })
            put("required", JSONArray().apply { put("title"); put("message") })
        }
        registry.register("notification", "Send an Android notification to the user's notification tray", params) { args ->
            val title = args.getString("title")
            val message = args.getString("message")
            runCatching {
                val channelId = if (args.optString("channel", "info") == "alert") "agent_alerts" else "agent_service"
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
                val notification = android.app.Notification.Builder(context, channelId)
                    .setContentTitle(title)
                    .setContentText(message)
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setAutoCancel(true)
                    .build()
                nm.notify(System.currentTimeMillis().toInt() and 0xFFFF, notification)
                "Notification sent: $title"
            }.getOrElse { "Error sending notification: ${it.message}" }
        }
    }

    private fun registerClipboard(registry: ToolRegistry, context: Context) {
        val params = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("action", JSONObject().put("type", "string").put("enum", JSONArray().apply { put("get"); put("set") }))
                put("text", JSONObject().put("type", "string"))
            })
            put("required", JSONArray().apply { put("action") })
        }
        registry.register("clipboard", "Read from or write to the Android system clipboard", params) { args ->
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            when (args.getString("action")) {
                "set" -> {
                    val text = args.optString("text", "")
                    cm.setPrimaryClip(ClipData.newPlainText("DSH", text))
                    "Copied ${text.length} chars to clipboard"
                }
                "get" -> if (cm.hasPrimaryClip()) cm.primaryClip?.getItemAt(0)?.text?.toString() ?: "(empty)" else "(empty)"
                else -> "Error: Unknown action"
            }
        }
    }

    private fun registerSettingsAccess(registry: ToolRegistry, elevation: ElevationManager, context: Context) {
        val params = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("action", JSONObject().put("type", "string").put("enum", JSONArray().apply { put("get"); put("set") }))
                put("namespace", JSONObject().put("type", "string").put("enum", JSONArray().apply { put("system"); put("secure"); put("global") }))
                put("key", JSONObject().put("type", "string"))
                put("value", JSONObject().put("type", "string"))
            })
            put("required", JSONArray().apply { put("action"); put("namespace"); put("key") })
        }
        registry.register("settings", "Read or write Android system settings (system/secure/global namespaces)", params) { args ->
            val action = args.getString("action")
            val ns = args.getString("namespace")
            val key = args.getString("key")
            when (action) {
                "get" -> {
                    if (elevation.detectHighestTier() != ElevationManager.Tier.SANDBOX) {
                        elevation.executeElevated("settings get $ns $key").stdout.trim()
                    } else runCatching {
                        when (ns) {
                            "system" -> Settings.System.getString(context.contentResolver, key) ?: "null"
                            "secure" -> Settings.Secure.getString(context.contentResolver, key) ?: "null"
                            "global" -> Settings.Global.getString(context.contentResolver, key) ?: "null"
                            else -> "Error: Unknown namespace"
                        }
                    }.getOrElse { "Error: ${it.message}" }
                }
                "set" -> {
                    val value = args.optString("value", "")
                    if (elevation.detectHighestTier() != ElevationManager.Tier.SANDBOX) {
                        val r = elevation.executeElevated("settings put $ns '$key' '$value'")
                        if (r.exitCode == 0) "Set $ns/$key = $value" else "Failed: ${r.stderr}"
                    } else "Error: Elevation required to write settings"
                }
                else -> "Error: Unknown action"
            }
        }
    }

    private fun registerFileManager(registry: ToolRegistry, elevation: ElevationManager) {
        val params = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("action", JSONObject().put("type", "string").put("enum", JSONArray().apply {
                    put("copy"); put("move"); put("delete"); put("mkdir"); put("stat"); put("find"); put("tree")
                }))
                put("path", JSONObject().put("type", "string"))
                put("destination", JSONObject().put("type", "string"))
                put("pattern", JSONObject().put("type", "string"))
                put("max_depth", JSONObject().put("type", "integer"))
            })
            put("required", JSONArray().apply { put("action"); put("path") })
        }
        registry.register("file_manager", "File operations with automatic elevation for protected paths", params) { args ->
            val action = args.getString("action")
            val path = args.getString("path")
            val cmd = when (action) {
                "copy" -> "cp -r \"$path\" \"${args.optString("destination", "")}\""
                "move" -> "mv \"$path\" \"${args.optString("destination", "")}\""
                "delete" -> "rm -rf \"$path\""
                "mkdir" -> "mkdir -p \"$path\""
                "stat" -> "stat \"$path\" && du -sh \"$path\" 2>/dev/null"
                "find" -> "find \"$path\" -maxdepth ${args.optInt("max_depth", 3)} -name \"${args.optString("pattern", "*")}\" 2>/dev/null | head -100"
                "tree" -> "find \"$path\" -maxdepth ${args.optInt("max_depth", 2)} 2>/dev/null | head -200"
                else -> return@register "Error: Unknown action: $action"
            }
            val r = elevation.executeElevated(cmd)
            r.stdout.ifEmpty { if (r.exitCode == 0) "Done" else r.stderr }
        }
    }

    private fun registerProcessManager(registry: ToolRegistry, elevation: ElevationManager) {
        val params = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("action", JSONObject().put("type", "string").put("enum", JSONArray().apply { put("list"); put("kill"); put("top") }))
                put("pid", JSONObject().put("type", "integer"))
                put("signal", JSONObject().put("type", "integer"))
                put("filter", JSONObject().put("type", "string"))
            })
            put("required", JSONArray().apply { put("action") })
        }
        registry.register("process_manager", "List, monitor, and kill running processes", params) { args ->
            val cmd = when (args.getString("action")) {
                "list" -> {
                    val filter = args.optString("filter", "")
                    if (filter.isNotEmpty()) "ps -A 2>/dev/null | grep -i '$filter' | head -50" else "ps -A 2>/dev/null | head -60"
                }
                "kill" -> {
                    val pid = args.optInt("pid", 0)
                    val sig = args.optInt("signal", 15)
                    if (pid <= 0) return@register "Error: valid pid required"
                    "kill -$sig $pid && echo 'Killed $pid'"
                }
                "top" -> "top -bn1 2>/dev/null | head -30 || ps -A | head -30"
                else -> return@register "Error: Unknown action"
            }
            val r = elevation.executeElevated(cmd)
            r.stdout.ifEmpty { r.stderr }
        }
    }

    private fun registerNetwork(registry: ToolRegistry, elevation: ElevationManager) {
        val params = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("action", JSONObject().put("type", "string").put("enum", JSONArray().apply {
                    put("ping"); put("dns"); put("curl"); put("ports"); put("interfaces"); put("wifi_info")
                }))
                put("target", JSONObject().put("type", "string"))
                put("count", JSONObject().put("type", "integer"))
                put("timeout", JSONObject().put("type", "integer"))
            })
            put("required", JSONArray().apply { put("action") })
        }
        registry.register("network", "Network utilities: ping, DNS lookup, curl, listening ports, interfaces, wifi diagnostics", params) { args ->
            val target = args.optString("target", "")
            val cmd = when (args.getString("action")) {
                "ping" -> "ping -c ${args.optInt("count", 4)} -W 3 ${target.ifEmpty { "8.8.8.8" }}"
                "dns" -> if (target.isEmpty()) return@register "Error: target required" else "nslookup $target 2>&1 || getent hosts $target"
                "curl" -> if (target.isEmpty()) return@register "Error: target required" else "curl -sS --connect-timeout ${args.optInt("timeout", 15)} -m 20 -L \"$target\" | head -c 12000"
                "ports" -> "ss -tlnp 2>/dev/null | head -30 || netstat -tln 2>/dev/null | head -30"
                "interfaces" -> "ip addr show 2>/dev/null || ifconfig 2>/dev/null"
                "wifi_info" -> "dumpsys wifi | grep -E 'mWifiInfo|SSID|LinkSpeed|RSSI|freq' | head -20"
                else -> return@register "Error: Unknown action"
            }
            val r = elevation.executeElevated(cmd)
            r.stdout.ifEmpty { r.stderr.ifEmpty { "Done" } }
        }
    }

    private fun registerSystemControl(registry: ToolRegistry, elevation: ElevationManager, context: Context) {
        val params = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("action", JSONObject().put("type", "string").put("enum", JSONArray().apply {
                    put("screen_on"); put("screen_off"); put("lock_now"); put("volume"); put("brightness")
                    put("rotation"); put("battery_saver"); put("logcat")
                }))
                put("value", JSONObject().put("type", "string"))
                put("lines", JSONObject().put("type", "integer"))
            })
            put("required", JSONArray().apply { put("action") })
        }
        registry.register("system_control", "System controls: screen wake/sleep/lock, volume, brightness, rotation, battery saver, logcat", params) { args ->
            val action = args.getString("action")
            if (action == "logcat") {
                val lines = args.optInt("lines", 100).coerceIn(10, 500)
                return@register elevation.executeElevated("logcat -d -t $lines").stdout
            }
            if (elevation.detectHighestTier() == ElevationManager.Tier.SANDBOX) {
                return@register "Error: Elevation (Shizuku/Stellar/ADB/SU) required for $action"
            }
            when (action) {
                "screen_on" -> elevation.executeElevated("input keyevent KEYCODE_WAKEUP").let { "Screen woken" }
                "screen_off", "lock_now" -> elevation.executeElevated("input keyevent KEYCODE_SLEEP").let { "Screen off" }
                "volume" -> elevation.executeElevated("cmd media_session volume --set ${args.optString("value", "5")} --stream 3").stdout.ifEmpty { "Volume updated" }
                "brightness" -> elevation.executeElevated("settings put system screen_brightness ${args.optString("value", "128")}").let { "Brightness updated" }
                "rotation" -> when (args.optString("value", "auto")) {
                    "auto" -> elevation.executeElevated("settings put system accelerometer_rotation 1").let { "Auto-rotation enabled" }
                    "portrait" -> elevation.executeElevated("settings put system accelerometer_rotation 0 && settings put system user_rotation 0").let { "Portrait locked" }
                    "landscape" -> elevation.executeElevated("settings put system accelerometer_rotation 0 && settings put system user_rotation 1").let { "Landscape locked" }
                    else -> "Error: value should be auto/portrait/landscape"
                }
                "battery_saver" -> {
                    val m = if (args.optString("value", "on") == "on") "1" else "0"
                    elevation.executeElevated("settings put global low_power $m").let { "Battery saver $m" }
                }
                else -> "Error: Unknown action: $action"
            }
        }
    }
}
