package com.dsh.native_.shell

import android.content.Context
import android.content.res.AssetManager
import android.system.Os
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPInputStream

/**
 * Unpacks the embedded native ARM64 workstation archive (`workstation.tar.gz`),
 * static web fonts/icons (`assets/web`), and W^X-compliant `$nativeLibraryDir`
 * symlinks into `$filesDir/usr`, then exports POSIX environment variables.
 */
object WorkstationInstaller {
    private const val STAMP_NAME = ".dsh_workstation_v2"

    @Volatile
    private var installed = false

    fun ensureInstalled(context: Context) {
        val filesDir = context.filesDir
        val usrDir = File(filesDir, "usr")
        val binDir = File(usrDir, "bin")
        val gitCoreDir = File(usrDir, "libexec/git-core")
        val webDir = File(filesDir, "web")
        val nativeLibDir = context.applicationInfo.nativeLibraryDir

        val pkgStamp = runCatching {
            val pi = context.packageManager.getPackageInfo(context.packageName, 0)
            "${pi.lastUpdateTime}:$nativeLibDir"
        }.getOrDefault(nativeLibDir)

        val stampFile = File(usrDir, STAMP_NAME)
        val alreadyCurrent = installed || (stampFile.exists() && runCatching { stampFile.readText() }.getOrNull() == pkgStamp)

        if (!alreadyCurrent) {
            binDir.mkdirs()
            gitCoreDir.mkdirs()
            webDir.mkdirs()

            runCatching {
                context.assets.open("workstation.tar.gz").use { raw ->
                    extractTarGz(raw, usrDir)
                }
            }

            runCatching {
                copyAssetTree(context.assets, "web", webDir)
            }

            linkWorkstationBinaries(nativeLibDir, binDir, gitCoreDir)
            runCatching { stampFile.writeText(pkgStamp) }
        } else {
            // Re-verify symlinks quickly in case Android relocated nativeLibraryDir on upgrade
            linkWorkstationBinaries(nativeLibDir, binDir, gitCoreDir)
        }

        exportEnvironment(filesDir, usrDir, binDir, gitCoreDir, webDir, nativeLibDir)
        installed = true
    }

    private fun linkWorkstationBinaries(nativeLibDir: String, binDir: File, gitCoreDir: File) {
        val links = mapOf(
            File(binDir, "bash") to File(nativeLibDir, "libbash.so"),
            File(binDir, "sh") to File(nativeLibDir, "libbash.so"),
            File(binDir, "git") to File(nativeLibDir, "libgit.so"),
            File(binDir, "rg") to File(nativeLibDir, "librg.so"),
            File(binDir, "curl") to File(nativeLibDir, "libcurl_cli.so"),
            File(binDir, "qjs") to File(nativeLibDir, "libqjs_cli.so"),
            File(gitCoreDir, "git") to File(nativeLibDir, "libgit.so"),
            File(gitCoreDir, "git-remote-http") to File(nativeLibDir, "libgit-remote-http.so"),
            File(gitCoreDir, "git-remote-https") to File(nativeLibDir, "libgit-remote-http.so"),
            File(gitCoreDir, "git-remote-ftp") to File(nativeLibDir, "libgit-remote-http.so"),
            File(gitCoreDir, "git-remote-ftps") to File(nativeLibDir, "libgit-remote-http.so"),
            File(gitCoreDir, "git-upload-pack") to File(nativeLibDir, "libgit.so"),
            File(gitCoreDir, "git-receive-pack") to File(nativeLibDir, "libgit.so"),
            File(gitCoreDir, "git-upload-archive") to File(nativeLibDir, "libgit.so")
        )
        for ((link, target) in links) {
            if (!target.exists()) continue
            runCatching {
                link.parentFile?.mkdirs()
                val existingTarget = runCatching { Os.readlink(link.absolutePath) }.getOrNull()
                if (existingTarget != target.absolutePath) {
                    if (link.exists() || existingTarget != null) {
                        link.delete()
                    }
                    Os.symlink(target.absolutePath, link.absolutePath)
                }
            }
        }
    }

    private fun exportEnvironment(
        filesDir: File,
        usrDir: File,
        binDir: File,
        gitCoreDir: File,
        webDir: File,
        nativeLibDir: String
    ) {
        val certPem = File(usrDir, "etc/tls/cert.pem").absolutePath
        val templatesDir = File(usrDir, "share/git-core/templates").absolutePath
        val existingPath = Os.getenv("PATH") ?: "/system/bin:/vendor/bin"
        val newPath = if (existingPath.startsWith(binDir.absolutePath)) existingPath else "${binDir.absolutePath}:$existingPath"

        val envMap = mapOf(
            "HOME" to filesDir.absolutePath,
            "TMPDIR" to File(usrDir, "tmp").apply { mkdirs() }.absolutePath,
            "DSH_LIB_DIR" to nativeLibDir,
            "DSH_USR_DIR" to usrDir.absolutePath,
            "DSH_WEB_DIR" to webDir.absolutePath,
            "LD_LIBRARY_PATH" to nativeLibDir,
            "PATH" to newPath,
            "SHELL" to File(binDir, "bash").absolutePath,
            "GIT_EXEC_PATH" to gitCoreDir.absolutePath,
            "GIT_TEMPLATE_DIR" to templatesDir,
            "GIT_CONFIG_NOSYSTEM" to "1",
            "SSL_CERT_FILE" to certPem,
            "CURL_CA_BUNDLE" to certPem,
            "GIT_SSL_CAINFO" to certPem
        )
        for ((k, v) in envMap) {
            runCatching { Os.setenv(k, v, true) }
        }
    }

    private fun copyAssetTree(assets: AssetManager, assetPath: String, destDir: File) {
        val list = assets.list(assetPath) ?: return
        if (list.isEmpty()) {
            destDir.parentFile?.mkdirs()
            assets.open(assetPath).use { ins ->
                FileOutputStream(destDir).use { outs ->
                    ins.copyTo(outs, 8192)
                }
            }
            return
        }
        destDir.mkdirs()
        for (child in list) {
            copyAssetTree(assets, "$assetPath/$child", File(destDir, child))
        }
    }

    private fun extractTarGz(rawIn: InputStream, destRoot: File) {
        val gzip = GZIPInputStream(BufferedInputStream(rawIn, 32768), 32768)
        val hdr = ByteArray(512)
        val buf = ByteArray(32768)
        var longNameOverride: String? = null

        while (readFully(gzip, hdr, 512) == 512) {
            if (hdr.all { it == 0.toByte() }) break
            val mode = parseOctal(hdr, 100, 8)
            val size = parseOctal(hdr, 124, 12)
            val typeFlag = hdr[156].toInt().toChar()

            val rawName = readCString(hdr, 0, 100)
            val prefix = readCString(hdr, 345, 155)
            val entryName = longNameOverride ?: if (prefix.isNotEmpty()) "$prefix/$rawName" else rawName
            longNameOverride = null

            val cleanRel = entryName.trimStart('/')
            val paddedSkip = (512L - (size % 512L)) % 512L

            if (typeFlag == 'L') {
                val baos = ByteArrayOutputStream()
                copyExact(gzip, size, buf) { chunk, len -> baos.write(chunk, 0, len) }
                skipExact(gzip, paddedSkip)
                longNameOverride = baos.toString(StandardCharsets.UTF_8.name()).trimEnd('\u0000')
                continue
            }

            if (cleanRel.isEmpty() || cleanRel.contains("..")) {
                skipExact(gzip, size + paddedSkip)
                continue
            }

            val outFile = File(destRoot, cleanRel)
            when (typeFlag) {
                '5' -> {
                    outFile.mkdirs()
                    skipExact(gzip, size + paddedSkip)
                }
                '0', '\u0000' -> {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos ->
                        copyExact(gzip, size, buf) { chunk, len -> fos.write(chunk, 0, len) }
                    }
                    skipExact(gzip, paddedSkip)
                    val perms = if ((mode and 0b001_000_000L) != 0L) 493 else 420 // 0755 vs 0644
                    runCatching { Os.chmod(outFile.absolutePath, perms) }
                }
                else -> {
                    skipExact(gzip, size + paddedSkip)
                }
            }
        }
    }

    private fun readFully(ins: InputStream, out: ByteArray, len: Int): Int {
        var off = 0
        while (off < len) {
            val n = ins.read(out, off, len - off)
            if (n <= 0) break
            off += n
        }
        return off
    }

    private fun copyExact(ins: InputStream, total: Long, buf: ByteArray, sink: (ByteArray, Int) -> Unit) {
        var rem = total
        while (rem > 0) {
            val want = if (rem > buf.size) buf.size else rem.toInt()
            val n = ins.read(buf, 0, want)
            if (n <= 0) break
            sink(buf, n)
            rem -= n
        }
    }

    private fun skipExact(ins: InputStream, bytes: Long) {
        var rem = bytes
        val scratch = ByteArray(4096)
        while (rem > 0) {
            val want = if (rem > scratch.size) scratch.size else rem.toInt()
            val n = ins.read(scratch, 0, want)
            if (n <= 0) break
            rem -= n
        }
    }

    private fun readCString(arr: ByteArray, off: Int, maxLen: Int): String {
        var end = off
        val limit = off + maxLen
        while (end < limit && arr[end] != 0.toByte()) end++
        return String(arr, off, end - off, StandardCharsets.UTF_8)
    }

    private fun parseOctal(arr: ByteArray, off: Int, len: Int): Long {
        var v = 0L
        for (i in off until off + len) {
            val b = arr[i].toInt() and 0xFF
            if (b == 0 || b == ' '.code) {
                if (v > 0) break
                continue
            }
            if (b in '0'.code..'7'.code) {
                v = (v shl 3) + (b - '0'.code)
            }
        }
        return v
    }
}
