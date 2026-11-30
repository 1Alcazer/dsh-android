package com.dsh.native_.shell

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Environment
import com.dsh.native_.service.DshAccessibilityService
import com.dsh.native_.service.DshDeviceAdminReceiver
import com.dsh.native_.service.SafBridge
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 5-Tier Near-Root Privilege Escalator for unrooted & rooted Android devices.
 *
 * Priority chain:
 *  1. SU (`uid=0` if rooted)
 *  2. Shizuku / Stellar Native Binder IPC (`uid=2000` ADB shell, zero external binaries)
 *  3. Local ADB TCP Loopback (`127.0.0.1:5555`, `uid=2000`, independent of Shizuku)
 *  4. External `rish` executable (if available)
 *  5. Native App Sandbox + Accessibility ScreenSense + Device Admin/Owner + SAF Tree Access
 */
class ElevationManager(
    private val context: Context,
    private val shellPool: ShellPool,
    val shizukuBridge: ShizukuBridge
) {
    enum class Tier { SU, SHIZUKU_BINDER, ADB_TCP, RISH_CLI, SANDBOX }

    val adbClient = AdbLoopbackClient(File(context.filesDir, "adb"))

    @Volatile
    var preferredTier: Tier? = null

    fun detectHighestTier(): Tier {
        preferredTier?.let { pref ->
            if (isTierAvailable(pref)) return pref
        }
        if (isSuAvailable()) return Tier.SU
        if (shizukuBridge.isBinderAlive() && shizukuBridge.hasBinderPermission()) return Tier.SHIZUKU_BINDER
        if (adbClient.isLoopbackReachable()) return Tier.ADB_TCP
        if (shizukuBridge.findRishPath() != null) return Tier.RISH_CLI
        return Tier.SANDBOX
    }

    fun isTierAvailable(tier: Tier): Boolean = when (tier) {
        Tier.SU -> isSuAvailable()
        Tier.SHIZUKU_BINDER -> shizukuBridge.isBinderAlive() && shizukuBridge.hasBinderPermission()
        Tier.ADB_TCP -> adbClient.isLoopbackReachable()
        Tier.RISH_CLI -> shizukuBridge.findRishPath() != null
        Tier.SANDBOX -> true
    }

    fun isSuAvailable(): Boolean {
        val candidates = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/vendor/bin/su", "/data/adb/magisk/magisk")
        if (candidates.none { File(it).exists() }) return false
        return runCatching {
            val p = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor(1500, TimeUnit.MILLISECONDS) && out.contains("uid=0")
        }.getOrDefault(false)
    }

    fun executeElevated(command: String, timeoutMs: Long = 30_000L): ShellResult {
        return when (detectHighestTier()) {
            Tier.SU -> executeSu(command, timeoutMs)
            Tier.SHIZUKU_BINDER, Tier.RISH_CLI -> shizukuBridge.execute(command, timeoutMs)
            Tier.ADB_TCP -> adbClient.execute(command, timeoutMs = timeoutMs)
            Tier.SANDBOX -> shellPool.execute(command, timeoutMs)
        }
    }

    /**
     * When Shizuku/Stellar is connected, optionally enable `adbd` on localhost:5555 so DSH
     * keeps an independent ADB loopback channel even if Shizuku closes.
     */
    fun bootstrapAdbLoopback(): ShellResult {
        if (!shizukuBridge.isAvailable()) {
            return ShellResult(-1, "", "Shizuku/Stellar not connected", 0L, false, "adb tcpip 5555")
        }
        return shizukuBridge.execute("setprop service.adb.tcp.port 5555 && stop adbd && start adbd")
    }

    private fun executeSu(command: String, timeoutMs: Long): ShellResult {
        val startNs = System.nanoTime()
        return try {
            val p = ProcessBuilder("su", "-c", command).start()
            val out = StringBuilder()
            val err = StringBuilder()
            val t1 = Thread { runCatching { p.inputStream.bufferedReader().use { out.append(it.readText()) } } }.apply { isDaemon = true; start() }
            val t2 = Thread { runCatching { p.errorStream.bufferedReader().use { err.append(it.readText()) } } }.apply { isDaemon = true; start() }
            val done = p.waitFor(timeoutMs.coerceAtLeast(500L), TimeUnit.MILLISECONDS)
            val ms = TimeUnit.NANOSECONDS.toMillis(maxOf(0L, System.nanoTime() - startNs))
            if (!done) {
                p.destroyForcibly()
                ShellResult(-1, out.toString(), "SU timed out", ms, true, command)
            } else {
                t1.join(500); t2.join(500)
                ShellResult(p.exitValue(), out.toString(), err.toString(), ms, false, command)
            }
        } catch (t: Throwable) {
            ShellResult(-1, "", t.message ?: "su failed", 0L, false, command)
        }
    }

    fun getStatusJson(): JSONObject {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
        val adminComp = ComponentName(context, DshDeviceAdminReceiver::class.java)
        val isAdmin = runCatching { dpm?.isAdminActive(adminComp) == true }.getOrDefault(false)
        val isOwner = runCatching { dpm?.isDeviceOwnerApp(context.packageName) == true }.getOrDefault(false)
        val allFiles = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager() else true
        val shizukuAlive = shizukuBridge.isBinderAlive()
        val shizukuPerm = if (shizukuAlive) shizukuBridge.hasBinderPermission() else false
        val adbTcp = adbClient.isLoopbackReachable()
        val activeTier = detectHighestTier()

        return JSONObject().apply {
            put("activeTier", activeTier.name)
            put("nativeCoreLoaded", NativeCore.isNativeLoaded)
            put("suAvailable", isSuAvailable())
            put("shizukuAlive", shizukuAlive)
            put("shizukuGranted", shizukuPerm)
            put("shizukuUid", if (shizukuAlive) shizukuBridge.getServerUid() else -1)
            put("rishAvailable", shizukuBridge.findRishPath() != null)
            put("adbLoopbackAvailable", adbTcp)
            put("accessibilityEnabled", DshAccessibilityService.isConnected())
            put("deviceAdminActive", isAdmin)
            put("deviceOwnerActive", isOwner)
            put("allFilesAccess", allFiles)
            put("safTreeCount", SafBridge.listTrees(context).size)
        }
    }
}
