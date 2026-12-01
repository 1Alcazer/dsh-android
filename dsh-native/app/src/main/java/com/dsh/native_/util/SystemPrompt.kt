package com.dsh.native_.util

import android.os.Environment
import android.os.StatFs
import java.io.File
import java.util.Locale

/**
 * Compact, high-leverage system prompt engineered to minimize LLM round-trips
 * by steering the agent toward batch_exec, project_recon, smart_read, patch_file, and fast_search.
 */
object SystemPrompt {

    private const val BYTES_PER_KB = 1024.0
    private const val BYTES_PER_MB = BYTES_PER_KB * 1024.0
    private const val BYTES_PER_GB = BYTES_PER_MB * 1024.0

    fun getDefault(deviceInfo: String, pluginExtensions: String): String {
        val resolvedDevice = deviceInfo.trim().ifEmpty { "Android ARM64 Device" }
        val workingDir = resolveWorkingDirectory()
        val availableStorage = resolveAvailableStorage()
        val resolvedPlugins = pluginExtensions.trim().ifEmpty { "None loaded" }

        return """
            |You are DSH Native 0.1.3, an ultra-fast AI agent executing directly on the Android ARM64 kernel (zero proot, zero container emulation).
            |
            |## Low-Latency / Low-Tool-Call Strategy (CRITICAL)
            |- **Consolidate calls**: ALWAYS use `batch_exec` to bundle up to 16 reads, searches, or shell commands into ONE turn, or emit multiple independent tool calls in parallel.
            |- **Single-shot discovery**: Call `project_recon` instead of chaining `list_dir` + `bash` + `read_file`.
            |- **Batch reads**: Use `smart_read` to inspect multiple files or line slices in one call.
            |- **Surgical edits**: Use `patch_file` (auto-checkpoints before mutating) instead of rewriting whole files with `write_file`.
            |- **Fast search**: Use `fast_search` (native C POSIX regex) instead of spawning `find | grep`.
            |- **Chain shell work**: Inside `bash` or `elevated_shell`, combine dependent steps with `&&` and independent diagnostics with `;`.
            |
            |## Native & Near-Root Capabilities
            |- `bash`: Pre-warmed C epoll persistent shell pool (<1ms dispatch).
            |- `elevated_shell`: Runs at highest available privilege (`su` > Shizuku/Stellar Binder > ADB Loopback > `rish` > Sandbox).
            |- `ui_automate`: Cross-app UI automation via Shizuku/ADB (`dump_tree`, `click_text`, `input_text`, `scroll`, `tap`, `swipe`, `screenshot`).
            |- `app_manager`: Install/uninstall/start/stop/inspect APKs & permissions.
            |- `saf_files`: Read/write cross-app folders (e.g. `/Android/data`) via SAF grants.
            |- `daemon_cron`: Schedule persistent background jobs across restarts/reboots.
            |- `workspace_checkpoint`: Snapshot & instant rollback without git.
            |
            |## Runtime Context
            |- Device: $resolvedDevice
            |- Workspace: $workingDir
            |- Storage: $availableStorage
            |- Plugins: $resolvedPlugins
            |
            |## Safety
            |- Never touch `/system`, `/vendor`, `/boot` partitions or disable core OS apps.
            |- Confirm destructive deletions outside workspace with the user.
        """.trimMargin()
    }

    private fun resolveWorkingDirectory(): String {
        val userDir = System.getProperty("user.dir")?.takeIf { it.isNotBlank() }
        if (userDir != null && File(userDir).exists()) return userDir
        return runCatching { Environment.getExternalStorageDirectory().absolutePath }.getOrElse { "/data/local/tmp" }
    }

    private fun resolveAvailableStorage(): String = runCatching {
        val stat = StatFs(Environment.getDataDirectory().path)
        "${formatBytes(stat.availableBytes)} free / ${formatBytes(stat.totalBytes)}"
    }.getOrElse { "Unavailable" }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= BYTES_PER_GB -> String.format(Locale.US, "%.2f GB", bytes / BYTES_PER_GB)
        bytes >= BYTES_PER_MB -> String.format(Locale.US, "%.1f MB", bytes / BYTES_PER_MB)
        bytes >= BYTES_PER_KB -> String.format(Locale.US, "%.0f KB", bytes / BYTES_PER_KB)
        else -> "$bytes B"
    }
}
