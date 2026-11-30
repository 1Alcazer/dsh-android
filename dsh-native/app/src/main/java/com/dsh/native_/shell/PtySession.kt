package com.dsh.native_.shell

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Interactive PTY terminal session backed by `forkpty()` in `libdshnative.so`.
 * Drives the in-app Terminal tab with real job control, resize (TIOCSWINSZ), and ANSI streaming.
 */
class PtySession(
    private val workingDir: String,
    private val onOutput: (String) -> Unit,
    private val onExit: () -> Unit
) {
    @Volatile private var pid: Int = -1
    @Volatile private var masterFd: Int = -1
    private val running = AtomicBoolean(false)
    private var readerThread: Thread? = null

    fun start(rows: Int = 32, cols: Int = 80): Boolean {
        if (running.get()) return true
        if (!NativeCore.isNativeLoaded) {
            onOutput("Native PTY library not loaded: ${NativeCore.loadError}\n")
            return false
        }
        val shellPath = listOf(
            "/data/user/0/com.agy/files/usr/bin/bash",
            "/system/bin/sh",
            "/bin/sh"
        ).firstOrNull { File(it).canExecute() } ?: "/system/bin/sh"

        val handles = NativeCore.nativeSpawnPty(shellPath, workingDir, rows, cols) ?: return false
        pid = handles[0].toInt()
        masterFd = handles[1].toInt()
        running.set(true)

        readerThread = Thread({
            while (running.get()) {
                val chunk = NativeCore.nativeReadPty(masterFd, 16384, 250)
                if (chunk != null && chunk.isNotEmpty()) {
                    onOutput(String(chunk, Charsets.UTF_8))
                } else if (!NativeCore.nativeIsAlive(pid)) {
                    break
                }
            }
            running.set(false)
            onExit()
        }, "DSH-PTY-Reader").apply {
            isDaemon = true
            start()
        }
        return true
    }

    fun write(input: String): Boolean {
        if (!running.get() || masterFd < 0) return false
        return NativeCore.nativeWritePty(masterFd, input.toByteArray(Charsets.UTF_8)) >= 0
    }

    fun resize(rows: Int, cols: Int) {
        if (running.get() && masterFd >= 0) {
            NativeCore.nativeResizePty(masterFd, rows.coerceIn(5, 200), cols.coerceIn(20, 400))
        }
    }

    fun isRunning(): Boolean = running.get() && pid > 0 && NativeCore.nativeIsAlive(pid)

    fun stop() {
        running.set(false)
        val p = pid
        val fd = masterFd
        pid = -1
        masterFd = -1
        if (NativeCore.isNativeLoaded && (p > 0 || fd >= 0)) {
            NativeCore.nativeClosePty(p, fd)
        }
        readerThread?.interrupt()
        readerThread = null
    }
}
