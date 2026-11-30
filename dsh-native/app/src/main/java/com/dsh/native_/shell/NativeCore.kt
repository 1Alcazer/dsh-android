package com.dsh.native_.shell

/**
 * JNI bridge to `libdshnative.so` (pure ARM64 C/POSIX engine).
 * Provides zero-polling `poll()` persistent pipe shells, `forkpty()` interactive PTYs,
 * process-group cleanup (`kill(-pgid)`), and C-accelerated tree/regex grep.
 */
object NativeCore {
    @Volatile
    var isNativeLoaded: Boolean = false
        private set

    @Volatile
    var loadError: String = ""
        private set

    init {
        try {
            System.loadLibrary("dshnative")
            isNativeLoaded = true
        } catch (t: Throwable) {
            isNativeLoaded = false
            loadError = t.message ?: t.javaClass.simpleName
        }
    }

    @JvmStatic external fun nativeSpawnPipeShell(
        shellPath: String,
        cwd: String?,
        envArray: Array<String>?
    ): LongArray?

    @JvmStatic external fun nativeExecInPipeShell(
        pid: Int,
        stdinFd: Int,
        stdoutFd: Int,
        stderrFd: Int,
        scriptBytes: ByteArray,
        markerBytes: ByteArray,
        timeoutMs: Long
    ): Array<Any>?

    @JvmStatic external fun nativeDestroyShell(pid: Int, stdinFd: Int, stdoutFd: Int, stderrFd: Int)

    @JvmStatic external fun nativeIsAlive(pid: Int): Boolean

    @JvmStatic external fun nativeSpawnPty(
        shellPath: String,
        cwd: String?,
        rows: Int,
        cols: Int
    ): LongArray?

    @JvmStatic external fun nativeReadPty(fd: Int, maxBytes: Int, timeoutMs: Int): ByteArray?

    @JvmStatic external fun nativeWritePty(fd: Int, bytes: ByteArray): Int

    @JvmStatic external fun nativeResizePty(fd: Int, rows: Int, cols: Int)

    @JvmStatic external fun nativeClosePty(pid: Int, fd: Int)

    @JvmStatic external fun nativeTree(rootPath: String, maxDepth: Int, maxEntries: Int): String

    @JvmStatic external fun nativeGrep(
        rootPath: String,
        pattern: String,
        maxResults: Int,
        caseInsensitive: Boolean
    ): String

    @JvmStatic external fun nativeMonotonicNs(): Long
}
