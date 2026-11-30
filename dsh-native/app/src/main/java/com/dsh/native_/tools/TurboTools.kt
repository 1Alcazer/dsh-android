package com.dsh.native_.tools

import com.dsh.native_.shell.NativeCore
import com.dsh.native_.shell.ShellPool
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * FIRST-IN-INDUSTRY LOW-TOOL-CALL-RATE SUPERPOWER TOOLS:
 * Designed to slash LLM round-trips by 3x-6x on mobile while maximizing accuracy:
 *  - batch_exec: Run multiple heterogeneous tools in parallel or fail-fast sequence in 1 turn
 *  - project_recon: Single-shot C-accelerated workspace tree + stack + git + manifest probe
 *  - smart_read: Batch read up to 12 files or line ranges in 1 call
 *  - patch_file: Multi-hunk surgical search-and-replace with automatic atomic checkpoint
 *  - fast_search: Native C POSIX regex grep across workspace trees
 *  - workspace_checkpoint: Create, list, and rollback lightweight file snapshots
 */
object TurboTools {

    private const val CHECKPOINTS_DIR_NAME = ".dsh_checkpoints"

    fun register(registry: ToolRegistry, shellPool: ShellPool, workspaceDir: File) {
        registerBatchExec(registry)
        registerProjectRecon(registry, shellPool, workspaceDir)
        registerSmartRead(registry)
        registerPatchFile(registry, workspaceDir)
        registerFastSearch(registry)
        registerCheckpointTool(registry, workspaceDir)
    }

    private fun registerBatchExec(registry: ToolRegistry) {
        val stepSchema = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("tool", JSONObject().put("type", "string").put("description", "Tool name (e.g. bash, read_file, patch_file, fast_search)"))
                put("args", JSONObject().put("type", "object").put("description", "Arguments object for that tool"))
            })
            put("required", JSONArray().apply { put("tool"); put("args") })
        }
        val params = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("steps", JSONObject().put("type", "array").put("items", stepSchema)
                    .put("description", "List of up to 16 operations to run in one turn"))
                put("mode", JSONObject().put("type", "string").put("enum", JSONArray().apply { put("parallel"); put("sequential") })
                    .put("description", "parallel (default for read/independent ops) or sequential (fail-fast)"))
                put("stop_on_error", JSONObject().put("type", "boolean").put("description", "Stop sequential execution on first error (default true)"))
            })
            put("required", JSONArray().apply { put("steps") })
        }
        registry.register(
            "batch_exec",
            "Execute multiple tool calls (up to 16) in parallel or sequential fail-fast mode in ONE single round-trip. Always prefer this over calling multiple tools one-by-one.",
            params
        ) { args ->
            val steps = args.optJSONArray("steps") ?: return@register "Error: 'steps' array required"
            val count = steps.length().coerceAtMost(16)
            if (count == 0) return@register "Error: 'steps' is empty"
            val mode = args.optString("mode", "parallel").lowercase()
            val stopOnError = args.optBoolean("stop_on_error", true)

            val calls = mutableListOf<Pair<String, String>>()
            for (i in 0 until count) {
                val item = steps.optJSONObject(i) ?: continue
                val toolName = item.optString("tool", "").trim()
                if (toolName == "batch_exec") {
                    return@register "Error: Nested batch_exec is not allowed"
                }
                val subArgs = item.optJSONObject("args")?.toString() ?: "{}"
                calls.add(toolName to subArgs)
            }

            val outArr = JSONArray()
            if (mode == "sequential") {
                for ((idx, pair) in calls.withIndex()) {
                    val res = registry.execute(pair.first, pair.second)
                    outArr.put(JSONObject().apply {
                        put("step", idx)
                        put("tool", pair.first)
                        put("success", res.success)
                        put("ms", res.executionTimeMs)
                        put("output", res.output)
                    })
                    if (stopOnError && !res.success) break
                }
            } else {
                val results = registry.executeParallel(calls)
                for ((idx, res) in results.withIndex()) {
                    outArr.put(JSONObject().apply {
                        put("step", idx)
                        put("tool", res.name)
                        put("success", res.success)
                        put("ms", res.executionTimeMs)
                        put("output", res.output)
                    })
                }
            }
            JSONObject().put("mode", mode).put("results", outArr).toString(2)
        }
    }

    private fun registerProjectRecon(registry: ToolRegistry, shellPool: ShellPool, workspaceDir: File) {
        val params = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("path", JSONObject().put("type", "string").put("description", "Directory to scan (defaults to workspace)"))
                put("max_depth", JSONObject().put("type", "integer").put("description", "Max tree depth (default 3)"))
                put("max_entries", JSONObject().put("type", "integer").put("description", "Max tree entries (default 150)"))
            })
        }
        registry.register(
            "project_recon",
            "Instant single-shot workspace recon: native C directory tree, detected languages/manifests, git status, and available CLI tools.",
            params
        ) { args ->
            val path = args.optString("path", "").ifBlank { workspaceDir.absolutePath }
            val dir = File(path)
            if (!dir.isDirectory) return@register "Error: Directory not found: $path"
            val maxDepth = args.optInt("max_depth", 3).coerceIn(1, 6)
            val maxEntries = args.optInt("max_entries", 150).coerceIn(10, 500)

            val tree = if (NativeCore.isNativeLoaded) {
                NativeCore.nativeTree(dir.absolutePath, maxDepth, maxEntries)
            } else {
                dir.walkTopDown().maxDepth(maxDepth).take(maxEntries)
                    .joinToString("\n") { f ->
                        val rel = f.relativeTo(dir).path.ifEmpty { "." }
                        if (f.isDirectory) "$rel/" else "$rel (${f.length()}B)"
                    }
            }

            val manifests = listOf(
                "package.json", "Cargo.toml", "build.gradle", "build.gradle.kts",
                "pyproject.toml", "requirements.txt", "go.mod", "AndroidManifest.xml", "build.sh", "Makefile"
            ).filter { File(dir, it).exists() }

            val gitRes = if (File(dir, ".git").exists()) {
                shellPool.execute("cd '${dir.absolutePath.replace("'", "'\\''")}' && git status -sb 2>/dev/null || true", 3000L).stdout.trim()
            } else ""

            val toolCheck = shellPool.execute(
                "for c in sh bash python3 node git clang javac kotlinc rustc cargo curl; do command -v \$c >/dev/null 2>&1 && printf '%s ' \$c; done",
                3000L
            ).stdout.trim()

            JSONObject().apply {
                put("root", dir.absolutePath)
                put("manifests", JSONArray(manifests))
                put("available_cli", toolCheck)
                if (gitRes.isNotEmpty()) put("git_status", gitRes)
                put("tree", tree)
            }.toString(2)
        }
    }

    private fun registerSmartRead(registry: ToolRegistry) {
        val fileSpec = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("path", JSONObject().put("type", "string"))
                put("start_line", JSONObject().put("type", "integer"))
                put("end_line", JSONObject().put("type", "integer"))
            })
            put("required", JSONArray().apply { put("path") })
        }
        val params = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("files", JSONObject().put("type", "array").put("items", fileSpec)
                    .put("description", "Up to 12 files or line ranges to read simultaneously"))
            })
            put("required", JSONArray().apply { put("files") })
        }
        registry.register(
            "smart_read",
            "Read up to 12 files or line slices in a single tool call. Use instead of sequential read_file calls.",
            params
        ) { args ->
            val files = args.optJSONArray("files") ?: return@register "Error: 'files' array required"
            val sb = StringBuilder()
            val limit = files.length().coerceAtMost(12)
            for (i in 0 until limit) {
                val item = files.optJSONObject(i) ?: continue
                val path = item.optString("path", "").trim()
                val f = File(path)
                sb.append("=== ").append(path).append(" ===\n")
                if (!f.isFile) {
                    sb.append("Error: File not found\n")
                    continue
                }
                val lines = f.readLines(Charsets.UTF_8)
                if (lines.isEmpty()) {
                    sb.append("(empty file)\n")
                    continue
                }
                val start = item.optInt("start_line", 1).coerceIn(1, lines.size)
                val end = item.optInt("end_line", minOf(lines.size, start + 199)).coerceIn(start, lines.size)
                for (ln in start..end) {
                    sb.append(ln).append(": ").append(lines[ln - 1]).append('\n')
                }
                if (end < lines.size) sb.append("... (${lines.size - end} more lines)\n")
            }
            sb.toString().take(48_000)
        }
    }

    private fun registerPatchFile(registry: ToolRegistry, workspaceDir: File) {
        val editObj = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("old", JSONObject().put("type", "string").put("description", "Exact existing text to replace"))
                put("new", JSONObject().put("type", "string").put("description", "Replacement text"))
            })
            put("required", JSONArray().apply { put("old"); put("new") })
        }
        val params = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("path", JSONObject().put("type", "string").put("description", "File path to patch"))
                put("edits", JSONObject().put("type", "array").put("items", editObj).put("description", "Ordered list of search-and-replace edits"))
                put("checkpoint", JSONObject().put("type", "boolean").put("description", "Save automatic backup snapshot before patching (default true)"))
            })
            put("required", JSONArray().apply { put("path"); put("edits") })
        }
        registry.register(
            "patch_file",
            "Apply multiple exact search-and-replace edits to a file atomically with automatic rollback checkpoint.",
            params
        ) { args ->
            val path = args.optString("path", "").trim()
            val file = File(path)
            if (!file.isFile) return@register "Error: File not found: $path"
            val edits = args.optJSONArray("edits") ?: return@register "Error: 'edits' array required"
            if (edits.length() == 0) return@register "Error: 'edits' is empty"

            var content = file.readText(Charsets.UTF_8)
            val original = content

            // Validate all hunks before mutating
            for (i in 0 until edits.length()) {
                val e = edits.optJSONObject(i) ?: return@register "Error: Invalid edit entry at $i"
                val oldStr = e.getString("old")
                val newStr = e.getString("new")
                val idx = content.indexOf(oldStr)
                if (idx < 0) {
                    return@register "Error: Hunk #$i target text not found in $path. Read the file slice first."
                }
                if (content.indexOf(oldStr, idx + oldStr.length) >= 0) {
                    return@register "Error: Hunk #$i target text matches multiple places in $path; provide more surrounding context."
                }
                content = content.replaceFirst(oldStr, newStr)
            }

            var cpId = ""
            if (args.optBoolean("checkpoint", true)) {
                cpId = createCheckpointForFiles(workspaceDir, "pre-patch-${file.name}", listOf(file))
            }

            val tmp = File(file.parentFile, ".${file.name}.tmp.${UUID.randomUUID().toString().take(6)}")
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
            "Patched ${file.name}: ${edits.length()} edit(s) applied (${original.length} -> ${content.length} chars)" +
                if (cpId.isNotEmpty()) ", checkpoint=$cpId" else ""
        }
    }

    private fun registerFastSearch(registry: ToolRegistry) {
        val params = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("path", JSONObject().put("type", "string").put("description", "Root file or directory path"))
                put("pattern", JSONObject().put("type", "string").put("description", "POSIX extended regex or literal search string"))
                put("max_results", JSONObject().put("type", "integer").put("description", "Maximum matches (default 100)"))
                put("case_insensitive", JSONObject().put("type", "boolean").put("description", "Case-insensitive search (default false)"))
            })
            put("required", JSONArray().apply { put("path"); put("pattern") })
        }
        registry.register(
            "fast_search",
            "Ultra-fast native C regex grep across directory trees, skipping .git, node_modules, and binary files.",
            params
        ) { args ->
            val path = args.getString("path")
            val pattern = args.getString("pattern")
            val maxResults = args.optInt("max_results", 100).coerceIn(1, 500)
            val ci = args.optBoolean("case_insensitive", false)
            val dir = File(path)
            if (!dir.exists()) return@register "Error: Path not found: $path"

            if (NativeCore.isNativeLoaded) {
                val res = NativeCore.nativeGrep(dir.absolutePath, pattern, maxResults, ci)
                res.ifEmpty { "(no matches)" }
            } else {
                val rx = if (ci) Regex(pattern, RegexOption.IGNORE_CASE) else Regex(pattern)
                val out = StringBuilder()
                var count = 0
                dir.walkTopDown()
                    .onEnter { it.name !in setOf(".git", "node_modules", ".gradle", "build") }
                    .filter { it.isFile && it.length() in 1..(2 * 1024 * 1024) }
                    .forEach { file ->
                        if (count >= maxResults) return@forEach
                        runCatching {
                            file.useLines { seq ->
                                seq.forEachIndexed { idx, line ->
                                    if (count < maxResults && rx.containsMatchIn(line)) {
                                        out.append(file.relativeTo(dir).path).append(':').append(idx + 1).append(':').append(line.take(240)).append('\n')
                                        count++
                                    }
                                }
                            }
                        }
                    }
                out.toString().ifEmpty { "(no matches)" }
            }
        }
    }

    private fun registerCheckpointTool(registry: ToolRegistry, workspaceDir: File) {
        val params = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("action", JSONObject().put("type", "string").put("enum", JSONArray().apply { put("create"); put("list"); put("rollback") }))
                put("label", JSONObject().put("type", "string").put("description", "Optional checkpoint label"))
                put("id", JSONObject().put("type", "string").put("description", "Checkpoint ID for rollback"))
            })
            put("required", JSONArray().apply { put("action") })
        }
        registry.register(
            "workspace_checkpoint",
            "Create, list, or rollback lightweight workspace snapshots for instant undo without git overhead.",
            params
        ) { args ->
            when (args.getString("action")) {
                "create" -> {
                    val label = args.optString("label", "manual")
                    val id = createCheckpoint(workspaceDir, label)
                    "Checkpoint created: $id"
                }
                "list" -> listCheckpoints(workspaceDir).toString(2)
                "rollback" -> {
                    val id = args.optString("id", "").trim()
                    if (id.isEmpty()) "Error: 'id' required for rollback"
                    else rollbackCheckpoint(workspaceDir, id)
                }
                else -> "Error: Unknown action"
            }
        }
    }

    fun createCheckpoint(workspaceDir: File, label: String): String {
        val files = workspaceDir.walkTopDown()
            .onEnter { it.name != CHECKPOINTS_DIR_NAME && it.name != ".git" && it.name != "build" }
            .filter { it.isFile && it.length() <= 4 * 1024 * 1024 }
            .take(500)
            .toList()
        return createCheckpointForFiles(workspaceDir, label, files)
    }

    private fun createCheckpointForFiles(workspaceDir: File, label: String, files: List<File>): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val safeLabel = label.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(24)
        val id = "${stamp}_$safeLabel"
        val cpDir = File(File(workspaceDir, CHECKPOINTS_DIR_NAME), id)
        val filesDir = File(cpDir, "files").apply { mkdirs() }
        val manifest = JSONArray()

        for (f in files) {
            if (!f.isFile) continue
            val rel = runCatching { f.relativeTo(workspaceDir).path }.getOrNull()
            val storedRel = rel?.takeIf { !it.startsWith("..") } ?: ("_abs" + f.absolutePath)
            val dst = File(filesDir, storedRel)
            dst.parentFile?.mkdirs()
            f.copyTo(dst, overwrite = true)
            manifest.put(JSONObject().apply {
                put("originalPath", f.absolutePath)
                put("storedRel", storedRel)
                put("size", f.length())
            })
        }
        File(cpDir, "manifest.json").writeText(JSONObject().apply {
            put("id", id)
            put("label", label)
            put("createdAt", System.currentTimeMillis())
            put("entries", manifest)
        }.toString(2))
        return id
    }

    fun listCheckpoints(workspaceDir: File): JSONArray {
        val root = File(workspaceDir, CHECKPOINTS_DIR_NAME)
        val arr = JSONArray()
        if (!root.isDirectory) return arr
        root.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name }?.forEach { dir ->
            val mf = File(dir, "manifest.json")
            if (mf.isFile) {
                runCatching {
                    val j = JSONObject(mf.readText())
                    arr.put(JSONObject().apply {
                        put("id", j.optString("id", dir.name))
                        put("label", j.optString("label", ""))
                        put("createdAt", j.optLong("createdAt", 0L))
                        put("fileCount", j.optJSONArray("entries")?.length() ?: 0)
                    })
                }
            }
        }
        return arr
    }

    fun rollbackCheckpoint(workspaceDir: File, id: String): String {
        val safeId = id.replace(Regex("[^a-zA-Z0-9._-]"), "")
        val cpDir = File(File(workspaceDir, CHECKPOINTS_DIR_NAME), safeId)
        val mf = File(cpDir, "manifest.json")
        if (!mf.isFile) return "Error: Checkpoint '$id' not found"
        val j = JSONObject(mf.readText())
        val entries = j.optJSONArray("entries") ?: return "Error: Empty checkpoint"
        val filesDir = File(cpDir, "files")
        var restored = 0
        for (i in 0 until entries.length()) {
            val e = entries.getJSONObject(i)
            val src = File(filesDir, e.getString("storedRel"))
            val dst = File(e.getString("originalPath"))
            if (src.isFile) {
                dst.parentFile?.mkdirs()
                src.copyTo(dst, overwrite = true)
                restored++
            }
        }
        return "Rolled back checkpoint '$safeId': restored $restored file(s)"
    }
}
