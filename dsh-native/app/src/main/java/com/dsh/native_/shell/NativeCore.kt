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

    // ==================== Hybrid Rust + Zig + C++20 Server & CoW Bridge ====================

    @JvmStatic external fun nativeSetLibDir(libDir: String)

    @JvmStatic external fun nativeServerStart(
        host: String,
        port: Int,
        workspace: String,
        dataDir: String
    ): Int

    @JvmStatic external fun nativeServerPort(): Int

    @JvmStatic external fun nativeServerStop()

    @JvmStatic external fun nativeOnHttpChunk(handle: Long, chunk: ByteArray, len: Int)

    @JvmStatic external fun nativeCowBegin(workspace: String, worldId: String, parentStep: Int): String

    @JvmStatic external fun nativeCowSpeculate(workspace: String, branches: Array<String>, verifyCmd: String): String

    /**
     * Native Conscrypt/BoringSSL HTTPS bridge invoked directly from Rust when running inside Android APK.
     * Supports streaming SSE chunks back through [nativeOnHttpChunk] cleanly.
     */
    @JvmStatic
    fun jniHttpsRequest(
        method: String,
        urlStr: String,
        headersJson: String,
        body: ByteArray?,
        chunkHandle: Long,
        statusOut: IntArray
    ): ByteArray? {
        return try {
            val conn = (java.net.URL(urlStr).openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 20_000
                readTimeout = 120_000
                instanceFollowRedirects = false
                doInput = true
                val hdrs = org.json.JSONObject(headersJson)
                val keys = hdrs.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    setRequestProperty(k, hdrs.optString(k, ""))
                }
                if (body != null && body.isNotEmpty() || method == "POST" || method == "PUT" || method == "PATCH") {
                    doOutput = true
                    outputStream.use { os ->
                        if (body != null && body.isNotEmpty()) os.write(body)
                    }
                }
            }
            val code = conn.responseCode
            statusOut[0] = code
            val stream = if (code in 200..399) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val baos = java.io.ByteArrayOutputStream()
            if (stream != null) {
                val buf = ByteArray(8192)
                stream.use { ins ->
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        if (chunkHandle != 0L && isNativeLoaded) {
                            nativeOnHttpChunk(chunkHandle, buf, n)
                        }
                        baos.write(buf, 0, n)
                    }
                }
            }
            conn.disconnect()
            baos.toByteArray()
        } catch (t: Throwable) {
            statusOut[0] = -1
            (t.message ?: "HTTPS failed").toByteArray(Charsets.UTF_8)
        }
    }
}
