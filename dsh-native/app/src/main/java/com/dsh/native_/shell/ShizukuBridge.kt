package com.dsh.native_.shell

import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Unified Shizuku & Stellar privilege bridge.
 *
 * Tier A: Direct Android Binder IPC (`moe.shizuku.server.IShizukuService` / Stellar compatible)
 *         without requiring any external `rish` binary or third-party app directory.
 * Tier B: Local or system `rish` executable fallback.
 * Tier C: Standard `/system/bin/sh` fallback.
 */
class ShizukuBridge(
    private val applicationId: String? = null,
    private val context: Context? = null
) {

    companion object {
        private const val TAG = "ShizukuBridge"
        private const val DEFAULT_TIMEOUT_MS = 30_000L
        private const val STREAM_JOIN_TIMEOUT_MS = 500L

        private const val SHIZUKU_DESCRIPTOR = "moe.shizuku.server.IShizukuService"
        private const val REMOTE_PROC_DESCRIPTOR = "moe.shizuku.server.IRemoteProcess"
        private const val APP_DESCRIPTOR = "moe.shizuku.server.IShizukuApplication"

        private const val TX_GET_VERSION = 3
        private const val TX_GET_UID = 4
        private const val TX_NEW_PROCESS = 8
        private const val TX_GET_SELINUX = 9
        private const val TX_REQUEST_PERMISSION = 15
        private const val TX_CHECK_SELF_PERMISSION = 16
        private const val TX_ATTACH_APPLICATION = 18

        private const val RP_TX_OUT = 1
        private const val RP_TX_IN = 2
        private const val RP_TX_ERR = 3
        private const val RP_TX_WAIT_FOR = 4
        private const val RP_TX_DESTROY = 6

        private val PROVIDER_AUTHORITIES = listOf(
            "moe.shizuku.privileged.api",
            "roro.stellar.manager.shizuku",
            "com.stellar.privileged.api"
        )

        private val RISH_PATHS = listOf(
            "/data/user/0/com.dsh.native_/files/bin/rish",
            "/data/user/0/com.agy/files/usr/bin/rish",
            "/data/user/0/com.agy/files/runtime/bin/rish",
            "/data/local/tmp/rish"
        )

        private val PACKAGE_FLAGS = setOf("-f", "-d", "-e", "-s", "-3", "-i", "-u")
        private val SETTING_NAMESPACES = setOf("system", "secure", "global")

        private val sharedBinder = AtomicReference<IBinder?>(null)
        @Volatile var permissionGranted: Boolean = false
            private set

        @JvmStatic
        fun onBinderReceived(binder: IBinder?, pkgName: String = "com.dsh.native_") {
            if (binder == null || !binder.isBinderAlive) {
                sharedBinder.set(null)
                return
            }
            sharedBinder.set(binder)
            attachAppToService(binder, pkgName)
            permissionGranted = querySelfPermission(binder)
        }

        private fun attachAppToService(binder: IBinder, pkgName: String) {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                val appCallback = object : Binder() {
                    override fun onTransact(code: Int, d: Parcel, r: Parcel?, flags: Int): Boolean {
                        if (code == INTERFACE_TRANSACTION) {
                            r?.writeString(APP_DESCRIPTOR)
                            return true
                        }
                        if (code == 2 || code == 3) {
                            d.enforceInterface(APP_DESCRIPTOR)
                            if (code == 3) {
                                // dispatchRequestPermissionResult(int requestCode, Bundle data)
                                d.readInt()
                                val b = if (d.readInt() != 0) Bundle.CREATOR.createFromParcel(d) else null
                                permissionGranted = b?.getBoolean("allowed", false) ?: querySelfPermission(binder)
                            }
                            return true
                        }
                        return super.onTransact(code, d, r, flags)
                    }
                }
                data.writeInterfaceToken(SHIZUKU_DESCRIPTOR)
                data.writeStrongBinder(appCallback)
                val args = Bundle().apply {
                    putInt("shizuku:attach-api-version", 13)
                    putString("shizuku:attach-package-name", pkgName)
                }
                data.writeInt(1)
                args.writeToParcel(data, 0)
                binder.transact(TX_ATTACH_APPLICATION, data, reply, 0)
                reply.readException()
            } catch (t: Throwable) {
                Log.w(TAG, "attachApplication failed: ${t.message}")
            } finally {
                data.recycle()
                reply.recycle()
            }
        }

        private fun querySelfPermission(binder: IBinder): Boolean {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            return try {
                data.writeInterfaceToken(SHIZUKU_DESCRIPTOR)
                binder.transact(TX_CHECK_SELF_PERMISSION, data, reply, 0)
                reply.readException()
                reply.readInt() != 0
            } catch (_: Throwable) {
                false
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    fun refreshBinder(): Boolean {
        val existing = sharedBinder.get()
        if (existing != null && existing.isBinderAlive) {
            permissionGranted = querySelfPermission(existing)
            return true
        }
        val ctx = context ?: return false
        val pkg = applicationId ?: ctx.packageName
        for (auth in PROVIDER_AUTHORITIES) {
            runCatching {
                ctx.contentResolver.acquireUnstableContentProviderClient(auth)?.use { client ->
                    val args = Bundle().apply { putString("package", pkg) }
                    val res = client.call("sendBinder", null, args)
                    val b = res?.getBinder("binder")
                    if (b != null && b.isBinderAlive) {
                        onBinderReceived(b, pkg)
                        return true
                    }
                }
            }
        }
        return false
    }

    fun isBinderAlive(): Boolean {
        val b = sharedBinder.get()
        if (b != null && b.isBinderAlive) return true
        return refreshBinder()
    }

    fun hasBinderPermission(): Boolean {
        val b = sharedBinder.get() ?: return false
        if (!b.isBinderAlive) return false
        val ok = querySelfPermission(b)
        permissionGranted = ok
        return ok
    }

    fun requestPermission(requestCode: Int = 1001): Boolean {
        if (!isBinderAlive()) return false
        val b = sharedBinder.get() ?: return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(SHIZUKU_DESCRIPTOR)
            data.writeInt(requestCode)
            b.transact(TX_REQUEST_PERMISSION, data, reply, 0)
            reply.readException()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "requestPermission failed: ${t.message}")
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun getServerUid(): Int {
        val b = sharedBinder.get() ?: return -1
        if (!b.isBinderAlive) return -1
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(SHIZUKU_DESCRIPTOR)
            b.transact(TX_GET_UID, data, reply, 0)
            reply.readException()
            reply.readInt()
        } catch (_: Throwable) {
            -1
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun getServerVersion(): Int {
        val b = sharedBinder.get() ?: return -1
        if (!b.isBinderAlive) return -1
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(SHIZUKU_DESCRIPTOR)
            b.transact(TX_GET_VERSION, data, reply, 0)
            reply.readException()
            reply.readInt()
        } catch (_: Throwable) {
            -1
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun isAvailable(): Boolean = (isBinderAlive() && hasBinderPermission()) || findRishPath() != null

    fun execute(command: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): ShellResult {
        if (command.isBlank()) {
            return ShellResult(stdout = "", stderr = "Command must not be blank", exitCode = -1, command = command)
        }

        // 1. Direct Binder IPC (fastest, self-contained, zero external dependencies)
        if (isBinderAlive() && hasBinderPermission()) {
            executeViaBinder(command, timeoutMs)?.let { return it }
        }

        // 2. Fallback to rish binary if present
        val rishPath = findRishPath()
        if (rishPath != null) {
            try {
                return runProcess(listOf(rishPath, "-c", command), timeoutMs, useRishEnv = true, command = command)
            } catch (e: IOException) {
                Log.w(TAG, "Failed to launch rish at $rishPath", e)
            } catch (e: SecurityException) {
                Log.w(TAG, "Execution of rish denied at $rishPath", e)
            }
        }

        // 3. Fallback to standard shell
        return executeStandardShell(command, timeoutMs)
    }

    private fun executeViaBinder(command: String, timeoutMs: Long): ShellResult? {
        val service = sharedBinder.get() ?: return null
        val startNs = System.nanoTime()
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        val remoteProc: IBinder
        try {
            data.writeInterfaceToken(SHIZUKU_DESCRIPTOR)
            data.writeStringArray(arrayOf("/system/bin/sh", "-c", command))
            data.writeStringArray(null)
            data.writeString(null)
            service.transact(TX_NEW_PROCESS, data, reply, 0)
            reply.readException()
            remoteProc = reply.readStrongBinder() ?: return null
        } catch (t: Throwable) {
            Log.w(TAG, "newProcess via Shizuku Binder failed: ${t.message}")
            return null
        } finally {
            data.recycle()
            reply.recycle()
        }

        var inPfd: ParcelFileDescriptor? = null
        var errPfd: ParcelFileDescriptor? = null
        var outPfd: ParcelFileDescriptor? = null
        return try {
            outPfd = remoteGetPfd(remoteProc, RP_TX_OUT)
            outPfd?.close() // Close stdin so shell executes & terminates cleanly
            inPfd = remoteGetPfd(remoteProc, RP_TX_IN)
            errPfd = remoteGetPfd(remoteProc, RP_TX_ERR)

            val stdoutSb = StringBuilder()
            val stderrSb = StringBuilder()
            val tOut = inPfd?.let { p ->
                Thread {
                    runCatching { ParcelFileDescriptor.AutoCloseInputStream(p).bufferedReader().use { stdoutSb.append(it.readText()) } }
                }.apply { isDaemon = true; start() }
            }
            val tErr = errPfd?.let { p ->
                Thread {
                    runCatching { ParcelFileDescriptor.AutoCloseInputStream(p).bufferedReader().use { stderrSb.append(it.readText()) } }
                }.apply { isDaemon = true; start() }
            }

            val exitCode = remoteWaitForWithTimeout(remoteProc, timeoutMs)
            tOut?.join(STREAM_JOIN_TIMEOUT_MS)
            tErr?.join(STREAM_JOIN_TIMEOUT_MS)

            val elapsedUs = TimeUnit.NANOSECONDS.toMicros(maxOf(0L, System.nanoTime() - startNs))
            ShellResult(
                exitCode = exitCode,
                stdout = stdoutSb.toString(),
                stderr = stderrSb.toString(),
                executionTimeMs = elapsedUs / 1000L,
                timedOut = exitCode == -124,
                command = command,
                executionTimeUs = elapsedUs
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Binder process execution error: ${t.message}")
            runCatching { remoteVoid(remoteProc, RP_TX_DESTROY) }
            null
        } finally {
            runCatching { inPfd?.close() }
            runCatching { errPfd?.close() }
        }
    }

    private fun remoteGetPfd(proc: IBinder, tx: Int): ParcelFileDescriptor? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(REMOTE_PROC_DESCRIPTOR)
            proc.transact(tx, data, reply, 0)
            reply.readException()
            if (reply.readInt() != 0) ParcelFileDescriptor.CREATOR.createFromParcel(reply) else null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun remoteWaitForWithTimeout(proc: IBinder, timeoutMs: Long): Int {
        var exitCode = -124
        val worker = Thread {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(REMOTE_PROC_DESCRIPTOR)
                proc.transact(RP_TX_WAIT_FOR, data, reply, 0)
                reply.readException()
                exitCode = reply.readInt()
            } catch (_: Throwable) {
            } finally {
                data.recycle()
                reply.recycle()
            }
        }.apply { isDaemon = true; start() }
        worker.join(timeoutMs.coerceAtLeast(100L))
        if (worker.isAlive) {
            runCatching { remoteVoid(proc, RP_TX_DESTROY) }
            return -124
        }
        return exitCode
    }

    private fun remoteVoid(proc: IBinder, tx: Int) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(REMOTE_PROC_DESCRIPTOR)
            proc.transact(tx, data, reply, 0)
            reply.readException()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun executeAsShell(command: String): ShellResult = execute(command)

    fun installApk(apkPath: String): Boolean {
        if (apkPath.isBlank()) return false
        val result = execute("pm install -r ${shellQuote(apkPath)}")
        return result.exitCode == 0 && !result.stdout.contains("Failure", ignoreCase = true)
    }

    fun listPackages(filter: String = ""): List<String> {
        val trimmed = filter.trim()
        val isFlag = trimmed in PACKAGE_FLAGS
        val cmd = if (isFlag) "pm list packages $trimmed" else "pm list packages"
        val result = execute(cmd)
        if (result.exitCode != 0) return emptyList()
        return result.stdout.lineSequence()
            .map { it.trim().removePrefix("package:") }
            .filter { it.isNotEmpty() }
            .filter { isFlag || trimmed.isEmpty() || it.contains(trimmed, ignoreCase = true) }
            .toList()
    }

    fun forceStopApp(packageName: String): Boolean {
        if (packageName.isBlank()) return false
        return execute("am force-stop ${shellQuote(packageName)}").exitCode == 0
    }

    fun startActivity(component: String): Boolean {
        if (component.isBlank()) return false
        val result = execute("am start -n ${shellQuote(component)}")
        return result.exitCode == 0 && !result.stderr.contains("Error", ignoreCase = true)
    }

    fun getProperty(prop: String): String {
        if (prop.isBlank()) return ""
        val result = execute("getprop ${shellQuote(prop)}")
        return if (result.exitCode == 0) result.stdout.trim() else ""
    }

    fun changeSetting(namespace: String, key: String, value: String): Boolean {
        val ns = namespace.trim().lowercase()
        if (ns !in SETTING_NAMESPACES || key.isBlank()) return false
        return execute("settings put $ns ${shellQuote(key)} ${shellQuote(value)}").exitCode == 0
    }

    fun dumpSys(service: String): String {
        if (service.isBlank()) return ""
        val result = execute("dumpsys ${shellQuote(service)}")
        return if (result.exitCode == 0) result.stdout else ""
    }

    fun logcat(lines: Int = 100, filter: String = ""): String {
        val count = lines.coerceAtLeast(1)
        val filterArg = if (filter.isNotBlank()) " -s ${shellQuote(filter.trim())}" else ""
        val result = execute("logcat -d -t $count$filterArg")
        return if (result.exitCode == 0) result.stdout else ""
    }

    fun copyFile(src: String, dst: String): Boolean {
        if (src.isBlank() || dst.isBlank()) return false
        return execute("cp -f ${shellQuote(src)} ${shellQuote(dst)}").exitCode == 0
    }

    fun listDir(path: String): List<String> {
        if (path.isBlank()) return emptyList()
        val result = execute("ls -1A ${shellQuote(path)}")
        if (result.exitCode != 0) return emptyList()
        return result.stdout.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    }

    fun findRishPath(): String? =
        RISH_PATHS.firstOrNull { path ->
            File(path).let { it.exists() && it.isFile && it.canExecute() }
        }

    private fun executeStandardShell(command: String, timeoutMs: Long): ShellResult {
        val shellBin = if (File("/system/bin/sh").exists()) "/system/bin/sh" else "sh"
        return try {
            runProcess(listOf(shellBin, "-c", command), timeoutMs, useRishEnv = false, command = command)
        } catch (e: Exception) {
            ShellResult(stdout = "", stderr = e.message ?: "Shell execution failed", exitCode = -1, command = command)
        }
    }

    private fun runProcess(
        commandArgs: List<String>,
        timeoutMs: Long,
        useRishEnv: Boolean,
        command: String
    ): ShellResult {
        val startNs = System.nanoTime()
        val builder = ProcessBuilder(commandArgs)
        if (useRishEnv) {
            val pkg = applicationId ?: context?.packageName
            if (!pkg.isNullOrBlank()) builder.environment()["RISH_APPLICATION_ID"] = pkg
        }
        val process = builder.start()
        val stdoutOut = StringBuilder()
        val stderrOut = StringBuilder()
        val stdoutThread = readStreamAsync(process.inputStream, stdoutOut)
        val stderrThread = readStreamAsync(process.errorStream, stderrOut)

        return try {
            val completed = process.waitFor(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(maxOf(0L, System.nanoTime() - startNs))
            if (!completed) {
                process.destroyForcibly()
                stdoutThread.join(STREAM_JOIN_TIMEOUT_MS)
                stderrThread.join(STREAM_JOIN_TIMEOUT_MS)
                ShellResult(stdout = stdoutOut.toString(), stderr = "$stderrOut\nTimed out after ${timeoutMs}ms".trim(), exitCode = -1, executionTimeMs = elapsedMs, timedOut = true, command = command)
            } else {
                stdoutThread.join(); stderrThread.join()
                ShellResult(stdout = stdoutOut.toString(), stderr = stderrOut.toString(), exitCode = process.exitValue(), executionTimeMs = elapsedMs, timedOut = false, command = command)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            process.destroyForcibly()
            ShellResult(stdout = stdoutOut.toString(), stderr = "Command interrupted", exitCode = -1, command = command)
        }
    }

    private fun readStreamAsync(stream: InputStream, target: StringBuilder): Thread =
        Thread { runCatching { stream.bufferedReader().use { target.append(it.readText()) } } }
            .apply { isDaemon = true; start() }

    private fun shellQuote(arg: String): String = "'" + arg.replace("'", "'\"'\"'") + "'"
}
