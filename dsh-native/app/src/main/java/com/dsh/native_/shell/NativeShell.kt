package com.dsh.native_.shell

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Result of executing a command inside [NativeShell] or elevated bridges. */
data class ShellResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val executionTimeMs: Long = 0L,
    val timedOut: Boolean = false,
    val command: String = "",
    val executionTimeUs: Long = executionTimeMs * 1000L
)

/**
 * High-performance persistent interactive shell executing directly on the Android Linux kernel.
 *
 * Uses [NativeCore] (`libdshnative.so`: `pipe2` + `fork` + `setpgid` + `poll()`) for zero-polling
 * sub-millisecond command execution and guaranteed process-group cleanup, with automatic fallback
 * to JVM [ProcessBuilder] when running on non-Android host tests.
 */
class NativeShell @JvmOverloads constructor(
    workingDir: String = "/data/local/tmp",
    env: Map<String, String> = emptyMap(),
    private val redirectErrorStream: Boolean = false
) {
    enum class LifecycleState { CREATED, RUNNING, STOPPED, DESTROYED }

    companion object {
        private const val BUFFER_SIZE = 64 * 1024
        private const val SIGNAL_GRACE_MS = 200L
        private const val SPIN_POLLS = 16
        private const val MIN_PARK_NANOS = 100_000L
        private const val MAX_PARK_NANOS = 1_000_000L

        private val ANDROID_PATHS = listOf(
            "/system/bin", "/system/xbin", "/vendor/bin",
            "/apex/com.android.runtime/bin", "/apex/com.android.art/bin",
            "/sbin", "/data/local/tmp/bin"
        )
        private val BASH_CANDIDATES = listOf(
            "/system/bin/bash", "/system/xbin/bash", "/vendor/bin/bash",
            "/data/local/tmp/bin/bash", "/data/user/0/com.agy/files/usr/bin/bash",
            "/bin/bash"
        )
    }

    private val lifecycleLock = ReentrantLock()
    private val executeLock = ReentrantLock()
    private val envMap = ConcurrentHashMap<String, String>(env)
    private val cmdSeq = AtomicLong(0L)

    // Native C pipe-shell handles (active when NativeCore.isNativeLoaded == true)
    @Volatile private var nativePid: Int = -1
    @Volatile private var nativeStdinFd: Int = -1
    @Volatile private var nativeStdoutFd: Int = -1
    @Volatile private var nativeStderrFd: Int = -1
    @Volatile private var usingNativeEngine: Boolean = false

    // JVM fallback handles
    private val stdoutCollector = StreamCollector(BUFFER_SIZE)
    private val stderrCollector = StreamCollector(BUFFER_SIZE)
    @Volatile private var process: Process? = null
    @Volatile private var shellPid: Long = -1L
    private var stdin: OutputStream? = null
    private var stdout: InputStream? = null
    private var stderr: InputStream? = null

    @Volatile private var asyncExecutor: ExecutorService = newAsyncExecutor()
    @Volatile private var currentWorkingDir: String = workingDir
    @Volatile private var state: LifecycleState = LifecycleState.CREATED

    fun start(): Boolean = lifecycleLock.withLock {
        if (isAlive()) return true
        if (asyncExecutor.isShutdown) asyncExecutor = newAsyncExecutor()
        if (state == LifecycleState.DESTROYED) state = LifecycleState.CREATED

        val shellCmd = resolveShellCommand()
        val envPairs = buildEnvArray()

        if (NativeCore.isNativeLoaded) {
            val handles = NativeCore.nativeSpawnPipeShell(
                shellCmd[0],
                currentWorkingDir.takeIf { File(it).isDirectory },
                envPairs
            )
            if (handles != null && handles.size == 4 && handles[0] > 0) {
                nativePid = handles[0].toInt()
                nativeStdinFd = handles[1].toInt()
                nativeStdoutFd = handles[2].toInt()
                nativeStderrFd = handles[3].toInt()
                usingNativeEngine = true
                state = LifecycleState.RUNNING
                val init = executeLock.withLock {
                    executeNativeLocked("cd ${shellQuote(currentWorkingDir)} 2>/dev/null || true", 5000L)
                }
                if (!init.timedOut && nativeIsAliveSafe()) {
                    shellPid = nativePid.toLong()
                    return true
                }
                destroyNativeHandles()
            }
        }

        // Fallback to JVM ProcessBuilder
        return startJvmFallback(shellCmd)
    }

    private fun startJvmFallback(shellCmd: List<String>): Boolean {
        return try {
            val pb = ProcessBuilder(shellCmd).apply {
                redirectErrorStream(this@NativeShell.redirectErrorStream)
                File(currentWorkingDir).takeIf { it.isDirectory }?.let { directory(it) }
                val procEnv = environment()
                procEnv["PATH"] = buildPath(envMap["PATH"] ?: procEnv["PATH"])
                procEnv.putIfAbsent("HOME", currentWorkingDir)
                procEnv.putIfAbsent("TMPDIR", "/data/local/tmp")
                procEnv.putIfAbsent("TERM", "xterm-256color")
                envMap.forEach { (k, v) -> if (k != "PATH") procEnv[k] = v }
            }
            val proc = pb.start()
            process = proc
            stdin = proc.outputStream
            stdout = proc.inputStream
            stderr = if (redirectErrorStream) null else proc.errorStream
            usingNativeEngine = false
            state = LifecycleState.RUNNING

            val initResult = executeLock.withLock {
                executeJvmLocked("cd ${shellQuote(currentWorkingDir)} 2>/dev/null; echo \$\$", 5000L)
            }
            if (initResult.timedOut || !proc.isAlive) {
                terminateProcess(proc)
                state = LifecycleState.STOPPED
                false
            } else {
                shellPid = initResult.stdout.trim().lines().lastOrNull()?.toLongOrNull() ?: -1L
                true
            }
        } catch (_: IOException) {
            state = LifecycleState.STOPPED
            false
        }
    }

    fun execute(command: String, timeoutMs: Long = 30000): ShellResult = executeLock.withLock {
        if (!isAlive()) {
            if (!start()) return@withLock errorResult(command, "Shell process could not start", System.nanoTime())
        }
        return@withLock if (usingNativeEngine) {
            executeNativeLocked(command, timeoutMs)
        } else {
            executeJvmLocked(command, timeoutMs)
        }
    }

    fun executeAsync(command: String, timeoutMs: Long = 30000, callback: (ShellResult) -> Unit) {
        val exec = asyncExecutor
        if (exec.isShutdown) {
            callback(errorResult(command, "Shell has been destroyed", System.nanoTime()))
            return
        }
        exec.execute { callback(execute(command, timeoutMs)) }
    }

    fun isAlive(): Boolean {
        if (usingNativeEngine) {
            val alive = nativeIsAliveSafe()
            if (!alive && state == LifecycleState.RUNNING) state = LifecycleState.STOPPED
            return alive
        }
        val proc = process ?: return false
        val alive = proc.isAlive
        if (!alive && state == LifecycleState.RUNNING) state = LifecycleState.STOPPED
        return alive
    }

    fun destroy() {
        lifecycleLock.withLock {
            state = LifecycleState.DESTROYED
            shellPid = -1L
            if (usingNativeEngine) {
                destroyNativeHandles()
            }
            val proc = process
            process = null
            if (proc != null) terminateProcess(proc)
            closeQuietly(stdin); closeQuietly(stdout); closeQuietly(stderr)
            stdin = null; stdout = null; stderr = null
        }
        asyncExecutor.shutdownNow()
    }

    fun setWorkingDir(dir: String) {
        currentWorkingDir = dir
        if (isAlive()) execute("cd ${shellQuote(dir)}")
    }

    fun setEnv(key: String, value: String) {
        require(key.isNotEmpty() && (key[0].isLetter() || key[0] == '_') &&
            key.all { it.isLetterOrDigit() || it == '_' }) { "Invalid env name: $key" }
        envMap[key] = value
        if (isAlive()) {
            val v = if (key == "PATH") buildPath(value) else value
            execute("export $key=${shellQuote(v)}")
        }
    }

    fun getEnv(): Map<String, String> = Collections.unmodifiableMap(HashMap(envMap))
    fun getLifecycleState(): LifecycleState = state
    fun isUsingNativeC(): Boolean = usingNativeEngine

    private fun nativeIsAliveSafe(): Boolean =
        nativePid > 0 && NativeCore.isNativeLoaded && NativeCore.nativeIsAlive(nativePid)

    private fun destroyNativeHandles() {
        val pid = nativePid
        val inFd = nativeStdinFd
        val outFd = nativeStdoutFd
        val errFd = nativeStderrFd
        nativePid = -1; nativeStdinFd = -1; nativeStdoutFd = -1; nativeStderrFd = -1
        if (NativeCore.isNativeLoaded && (pid > 0 || inFd >= 0 || outFd >= 0 || errFd >= 0)) {
            NativeCore.nativeDestroyShell(pid, inFd, outFd, errFd)
        }
    }

    private fun executeNativeLocked(command: String, timeoutMs: Long): ShellResult {
        val startNs = System.nanoTime()
        if (nativePid <= 0 || nativeStdinFd < 0 || nativeStdoutFd < 0 || nativeStderrFd < 0) {
            return errorResult(command, "Native shell handle unavailable", startNs)
        }

        val marker = "__DSH_M_${cmdSeq.incrementAndGet()}_${UUID.randomUUID().toString().replace("-", "").take(10)}__"
        val markerBytes = marker.toByteArray(Charsets.US_ASCII)
        val trimmed = command.trimEnd('\r', '\n')
        val script = buildString(trimmed.length + 128) {
            if (trimmed.isNotEmpty()) append(trimmed).append('\n')
            append("__dsh_ec=\$?\n")
            append("printf '%s:%d\\n' '").append(marker).append("' \"\$__dsh_ec\"\n")
            append("printf '%s\\n' '").append(marker).append("' >&2\n")
        }

        val raw = NativeCore.nativeExecInPipeShell(
            nativePid, nativeStdinFd, nativeStdoutFd, nativeStderrFd,
            script.toByteArray(Charsets.UTF_8), markerBytes, timeoutMs
        ) ?: return errorResult(command, "JNI nativeExecInPipeShell returned null", startNs)

        val outBytes = raw[0] as? ByteArray ?: ByteArray(0)
        val errBytes = raw[1] as? ByteArray ?: ByteArray(0)
        val meta = raw[2] as? LongArray ?: longArrayOf(-1, 0, 0, 0)

        val exitCode = meta[0].toInt()
        val elapsedUs = meta[1]
        val timedOut = meta[2] != 0L
        val aliveAfter = meta[3] != 0L
        if (!aliveAfter || timedOut) {
            destroyNativeHandles()
            state = LifecycleState.STOPPED
        }

        return ShellResult(
            exitCode = exitCode,
            stdout = String(outBytes, Charsets.UTF_8),
            stderr = String(errBytes, Charsets.UTF_8),
            executionTimeMs = elapsedUs / 1000L,
            timedOut = timedOut,
            command = command,
            executionTimeUs = elapsedUs
        )
    }

    private fun executeJvmLocked(command: String, timeoutMs: Long): ShellResult {
        val startNs = System.nanoTime()
        val proc = process ?: return errorResult(command, "Shell process is null", startNs)
        val outStream = stdin ?: return errorResult(command, "Shell stdin unavailable", startNs)
        val inStream = stdout ?: return errorResult(command, "Shell stdout unavailable", startNs)
        val errStream = stderr

        stdoutCollector.reset(); stderrCollector.reset()
        stdoutCollector.drain(inStream); errStream?.let { stderrCollector.drain(it) }
        stdoutCollector.reset(); stderrCollector.reset()

        val marker = "__DSH_M_${cmdSeq.incrementAndGet()}_${UUID.randomUUID().toString().replace("-", "").take(12)}__"
        val markerBytes = marker.toByteArray(Charsets.US_ASCII)
        val trimmed = command.trimEnd('\r', '\n')
        val script = buildString(trimmed.length + 128) {
            if (trimmed.isNotEmpty()) append(trimmed).append('\n')
            append("__dsh_ec=\$?\n")
            append("printf '%s:%d\\n' '").append(marker).append("' \"\$__dsh_ec\"\n")
            if (!redirectErrorStream) append("printf '%s\\n' '").append(marker).append("' >&2\n")
        }

        try {
            outStream.write(script.toByteArray(Charsets.UTF_8))
            outStream.flush()
        } catch (e: IOException) {
            state = LifecycleState.STOPPED
            return errorResult(command, "Failed writing to shell stdin: ${e.message}", startNs)
        }

        val deadlineNs = if (timeoutMs > 0) startNs + TimeUnit.MILLISECONDS.toNanos(timeoutMs) else Long.MAX_VALUE
        var idlePolls = 0

        while (true) {
            var readAny = stdoutCollector.pollForMarker(inStream, markerBytes)
            if (errStream != null && stderrCollector.pollForMarker(errStream, markerBytes)) readAny = true

            if (stdoutCollector.markerComplete && (redirectErrorStream || stderrCollector.markerComplete)) {
                val exitCode = stdoutCollector.markerSuffix().trim().toIntOrNull() ?: 0
                val elapsedUs = TimeUnit.NANOSECONDS.toMicros(maxOf(0L, System.nanoTime() - startNs))
                return ShellResult(
                    exitCode = exitCode,
                    stdout = stdoutCollector.outputBeforeMarker(),
                    stderr = if (redirectErrorStream) "" else stderrCollector.outputBeforeMarker(),
                    executionTimeMs = elapsedUs / 1000L,
                    timedOut = false,
                    command = command,
                    executionTimeUs = elapsedUs
                )
            }

            if (!proc.isAlive) {
                stdoutCollector.drain(inStream); errStream?.let { stderrCollector.drain(it) }
                state = LifecycleState.STOPPED
                val elapsedUs = TimeUnit.NANOSECONDS.toMicros(maxOf(0L, System.nanoTime() - startNs))
                return ShellResult(
                    exitCode = runCatching { proc.exitValue() }.getOrDefault(-1),
                    stdout = stdoutCollector.allOutput(),
                    stderr = if (redirectErrorStream) "" else stderrCollector.allOutput(),
                    executionTimeMs = elapsedUs / 1000L,
                    timedOut = false,
                    command = command,
                    executionTimeUs = elapsedUs
                )
            }

            if (System.nanoTime() >= deadlineNs) {
                terminateProcess(proc)
                state = LifecycleState.STOPPED
                val elapsedUs = TimeUnit.NANOSECONDS.toMicros(maxOf(0L, System.nanoTime() - startNs))
                return ShellResult(
                    exitCode = -1,
                    stdout = stdoutCollector.allOutput(),
                    stderr = if (redirectErrorStream) "" else stderrCollector.allOutput(),
                    executionTimeMs = elapsedUs / 1000L,
                    timedOut = true,
                    command = command,
                    executionTimeUs = elapsedUs
                )
            }

            if (readAny) {
                idlePolls = 0
            } else if (++idlePolls <= SPIN_POLLS) {
                Thread.yield()
            } else {
                LockSupport.parkNanos(minOf(MAX_PARK_NANOS, MIN_PARK_NANOS * (idlePolls - SPIN_POLLS)))
            }
        }
    }

    private fun resolveShellCommand(): List<String> {
        envMap["PATH"]?.split(':')?.filter { it.isNotBlank() }?.forEach { dir ->
            File(dir, "bash").takeIf { it.isFile && it.canExecute() }?.let { return listOf(it.absolutePath) }
        }
        BASH_CANDIDATES.forEach { path ->
            File(path).takeIf { it.isFile && it.canExecute() }?.let { return listOf(it.absolutePath) }
        }
        return if (File("/system/bin/sh").exists()) listOf("/system/bin/sh") else listOf("sh")
    }

    private fun buildEnvArray(): Array<String> {
        val merged = LinkedHashMap<String, String>(System.getenv())
        merged["PATH"] = buildPath(envMap["PATH"] ?: merged["PATH"])
        merged.putIfAbsent("HOME", currentWorkingDir)
        merged.putIfAbsent("TMPDIR", "/data/local/tmp")
        merged.putIfAbsent("TERM", "xterm-256color")
        envMap.forEach { (k, v) -> if (k != "PATH") merged[k] = v }
        return merged.entries.map { "${it.key}=${it.value}" }.toTypedArray()
    }

    private fun buildPath(existing: String?): String {
        val ordered = LinkedHashSet<String>()
        val appHome = envMap["HOME"] ?: currentWorkingDir
        if (appHome.isNotBlank()) {
            ordered.add("$appHome/bin"); ordered.add("$appHome/usr/bin")
        }
        envMap["PREFIX"]?.takeIf { it.isNotBlank() }?.let { ordered.add("$it/bin") }
        existing?.split(':')?.filter { it.isNotBlank() }?.forEach { ordered.add(it) }
        ordered.addAll(ANDROID_PATHS)
        return ordered.joinToString(":")
    }

    private fun terminateProcess(proc: Process) {
        val pid = shellPid
        if (pid > 0) signalProcessTree(pid, "TERM")
        proc.destroy()
        val exited = try { proc.waitFor(SIGNAL_GRACE_MS, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); false }
        if (!exited && proc.isAlive) {
            if (pid > 0) signalProcessTree(pid, "KILL")
            proc.destroyForcibly()
            runCatching { proc.waitFor(SIGNAL_GRACE_MS, TimeUnit.MILLISECONDS) }
        }
    }

    private fun signalProcessTree(pid: Long, signal: String) {
        runCatching {
            val sh = if (File("/system/bin/sh").exists()) "/system/bin/sh" else "sh"
            ProcessBuilder(sh, "-c", "pkill -$signal -P $pid 2>/dev/null; kill -$signal $pid 2>/dev/null")
                .start().waitFor(100, TimeUnit.MILLISECONDS)
        }
    }

    private fun newAsyncExecutor(): ExecutorService =
        Executors.newCachedThreadPool { r -> Thread(r, "NativeShell-Async").apply { isDaemon = true } }

    private fun errorResult(command: String, message: String, startNs: Long): ShellResult {
        val us = TimeUnit.NANOSECONDS.toMicros(maxOf(0L, System.nanoTime() - startNs))
        return ShellResult(-1, "", message, us / 1000L, false, command, us)
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
    private fun closeQuietly(c: Closeable?) = try { c?.close() } catch (_: IOException) {}

    private class StreamCollector(capacity: Int) {
        private val scratch = ByteArray(capacity)
        private var buf = ByteArray(capacity)
        private var size = 0
        private var scanFrom = 0
        private var markerIdx = -1
        private var lineEndIdx = -1

        val markerComplete: Boolean get() = markerIdx >= 0 && lineEndIdx >= 0

        fun reset() { size = 0; scanFrom = 0; markerIdx = -1; lineEndIdx = -1 }

        fun drain(stream: InputStream): Int {
            var total = 0
            while (true) {
                val avail = try { stream.available() } catch (_: IOException) { 0 }
                if (avail <= 0) break
                val n = try { stream.read(scratch, 0, minOf(avail, scratch.size)) } catch (_: IOException) { -1 }
                if (n <= 0) break
                append(scratch, n); total += n
            }
            return total
        }

        fun pollForMarker(stream: InputStream, marker: ByteArray): Boolean {
            if (drain(stream) <= 0) return false
            if (markerIdx < 0) {
                markerIdx = indexOf(marker, maxOf(0, scanFrom - marker.size))
                scanFrom = size
            }
            if (markerIdx >= 0 && lineEndIdx < 0) {
                lineEndIdx = indexOfByte('\n'.code.toByte(), markerIdx + marker.size)
            }
            return true
        }

        fun outputBeforeMarker(): String = extract(0, markerIdx)
        fun allOutput(): String = extract(0, size)
        fun markerSuffix(): String {
            val full = extract(markerIdx, lineEndIdx)
            val idx = full.indexOf("__:")
            return if (idx >= 0) full.substring(idx + 3) else ""
        }

        private fun append(src: ByteArray, len: Int) {
            val needed = size + len
            if (needed > buf.size) {
                var newCap = buf.size
                while (newCap < needed) newCap = newCap shl 1
                buf = buf.copyOf(newCap)
            }
            System.arraycopy(src, 0, buf, size, len)
            size = needed
        }

        private fun indexOf(pattern: ByteArray, fromIndex: Int): Int {
            val limit = size - pattern.size
            if (pattern.isEmpty() || limit < 0) return -1
            val first = pattern[0]
            for (i in maxOf(0, fromIndex)..limit) {
                if (buf[i] == first) {
                    var j = 1
                    while (j < pattern.size && buf[i + j] == pattern[j]) j++
                    if (j == pattern.size) return i
                }
            }
            return -1
        }

        private fun indexOfByte(target: Byte, fromIndex: Int): Int {
            for (i in maxOf(0, fromIndex) until size) if (buf[i] == target) return i
            return -1
        }

        private fun extract(start: Int, end: Int): String {
            val s = maxOf(0, start); val e = minOf(size, end)
            return if (e <= s) "" else String(buf, s, e - s, Charsets.UTF_8)
        }
    }
}
