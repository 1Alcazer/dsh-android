package com.dsh.native_.tools

import com.dsh.native_.shell.ShellPool
import com.dsh.native_.shell.ShellResult
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class BackgroundJob(
    val id: String,
    val command: String,
    val startTime: Long,
    val thread: Thread,
    @Volatile var result: ShellResult? = null,
    @Volatile var status: String = BashTool.STATUS_RUNNING
)

object BashTool {

    private const val DEFAULT_TIMEOUT_MS = 120_000L
    private const val MAX_TIMEOUT_MS = 600_000L
    private const val MAX_OUTPUT_CHARS = 32_000
    private const val MAX_LIST_ENTRIES = 500

    const val STATUS_RUNNING = "running"
    const val STATUS_COMPLETED = "completed"
    const val STATUS_FAILED = "failed"

    private val jobs = ConcurrentHashMap<String, BackgroundJob>()
    private val jobCounter = AtomicInteger(0)

    fun register(registry: ToolRegistry, shellPool: ShellPool) {
        registerBashTool(registry, shellPool)
        registerReadFileTool(registry)
        registerWriteFileTool(registry)
        registerListDirTool(registry)
    }

    fun listJobs(): List<BackgroundJob> = jobs.values.sortedBy { it.startTime }

    fun getJobOutput(id: String): String? {
        val job = jobs[id] ?: return null
        val elapsedMs = System.currentTimeMillis() - job.startTime
        val result = job.result
            ?: return "Job ${job.id} [${job.status}] (${elapsedMs}ms): ${job.command}"
        return "Job ${job.id} [${job.status}] (${elapsedMs}ms): ${job.command}\n${formatShellResult(result)}"
    }

    fun cancelJob(id: String): Boolean {
        val job = jobs[id] ?: return false
        if (job.status != STATUS_RUNNING) return false
        job.status = STATUS_FAILED
        job.thread.interrupt()
        return true
    }

    private fun registerBashTool(registry: ToolRegistry, shellPool: ShellPool) {
        val schema = buildSchema(
            mapOf(
                "command" to prop("string", "Shell command to execute"),
                "description" to prop("string", "Brief description of the command"),
                "run_in_background" to prop("boolean", "Run command asynchronously and return a job ID"),
                "timeout" to prop("integer", "Timeout in milliseconds (default 120000, max 600000)")
            ),
            listOf("command")
        )
        registry.register("bash", "Execute a native shell command via the shell pool", schema) { args ->
            val command = args.optString("command", "").trim()
            if (command.isEmpty()) return@register "Error: 'command' parameter is required."
            val runInBackground = args.optBoolean("run_in_background", false)
            val timeoutMs = args.optLong("timeout", DEFAULT_TIMEOUT_MS).coerceIn(1_000L, MAX_TIMEOUT_MS)
            if (runInBackground) {
                startBackgroundJob(command, timeoutMs, shellPool)
            } else {
                executeCommand(command, timeoutMs, shellPool)
            }
        }
    }

    private fun executeCommand(command: String, timeoutMs: Long, shellPool: ShellPool): String {
        val shell = shellPool.acquire()
        return try {
            formatShellResult(shell.execute(command, timeoutMs))
        } catch (e: Exception) {
            "Error executing command: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            shellPool.release(shell)
        }
    }

    private fun startBackgroundJob(command: String, timeoutMs: Long, shellPool: ShellPool): String {
        val jobId = "job-${jobCounter.incrementAndGet()}"
        val worker = Thread({
            val job = jobs[jobId] ?: return@Thread
            val shell = shellPool.acquire()
            try {
                val res = shell.execute(command, timeoutMs)
                job.result = res
                if (job.status == STATUS_RUNNING) {
                    job.status = if (res.exitCode == 0) STATUS_COMPLETED else STATUS_FAILED
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                job.status = STATUS_FAILED
                job.result = ShellResult(stdout = "", stderr = "Job cancelled", exitCode = 130)
            } catch (e: Exception) {
                job.status = STATUS_FAILED
                job.result = ShellResult(stdout = "", stderr = e.message ?: e.javaClass.simpleName, exitCode = 1)
            } finally {
                shellPool.release(shell)
            }
        }, "dsh-bg-$jobId").apply { isDaemon = true }

        jobs[jobId] = BackgroundJob(jobId, command, System.currentTimeMillis(), worker)
        worker.start()
        return "Started background job $jobId"
    }

    private fun registerReadFileTool(registry: ToolRegistry) {
        val schema = buildSchema(
            mapOf(
                "path" to prop("string", "Path to the file to read"),
                "start_line" to prop("integer", "1-based starting line number (inclusive)"),
                "end_line" to prop("integer", "1-based ending line number (inclusive)")
            ),
            listOf("path")
        )
        registry.register("read_file", "Read file contents, optionally within a line range", schema) { args ->
            val path = args.optString("path", "").trim()
            if (path.isEmpty()) return@register "Error: 'path' parameter is required."
            val file = File(path)
            if (!file.exists()) return@register "Error: File not found: $path"
            if (!file.isFile) return@register "Error: Not a regular file: $path"

            val lines = file.readLines(Charsets.UTF_8)
            if (lines.isEmpty()) return@register "(empty file)"

            val startLine = args.optInt("start_line", 1).coerceAtLeast(1)
            if (startLine > lines.size) {
                return@register "Error: start_line ($startLine) exceeds total lines (${lines.size})."
            }
            val endLine = args.optInt("end_line", lines.size).coerceIn(startLine, lines.size)
            val content = (startLine..endLine).joinToString("\n") { "$it: ${lines[it - 1]}" }
            truncateOutput(content)
        }
    }

    private fun registerWriteFileTool(registry: ToolRegistry) {
        val schema = buildSchema(
            mapOf(
                "path" to prop("string", "Destination file path"),
                "content" to prop("string", "Text content to write"),
                "append" to prop("boolean", "Append to existing file instead of overwriting")
            ),
            listOf("path", "content")
        )
        registry.register("write_file", "Write or append text content to a file", schema) { args ->
            val path = args.optString("path", "").trim()
            if (path.isEmpty()) return@register "Error: 'path' parameter is required."
            if (!args.has("content")) return@register "Error: 'content' parameter is required."

            val content = args.getString("content")
            val append = args.optBoolean("append", false)
            val file = File(path)
            if (file.isDirectory) return@register "Error: Path is a directory: $path"
            file.parentFile?.mkdirs()

            if (append) file.appendText(content, Charsets.UTF_8) else file.writeText(content, Charsets.UTF_8)
            "${if (append) "Appended" else "Wrote"} ${content.length} chars to ${file.absolutePath}"
        }
    }

    private fun registerListDirTool(registry: ToolRegistry) {
        val schema = buildSchema(
            mapOf(
                "path" to prop("string", "Directory path to list"),
                "recursive" to prop("boolean", "List subdirectories recursively"),
                "pattern" to prop("string", "Optional glob filename filter (e.g. *.kt)")
            ),
            listOf("path")
        )
        registry.register("list_dir", "List directory entries with optional recursion and glob filtering", schema) { args ->
            val path = args.optString("path", ".").ifBlank { "." }
            val dir = File(path)
            if (!dir.exists()) return@register "Error: Path not found: $path"
            if (!dir.isDirectory) return@register "Error: Not a directory: $path"

            val recursive = args.optBoolean("recursive", false)
            val regex = args.optString("pattern", "").takeIf { it.isNotBlank() }?.let(::globToRegex)
            val entries = if (recursive) dir.walkTopDown().drop(1).toList() else dir.listFiles()?.toList().orEmpty()
            val filtered = entries.filter { regex == null || regex.matches(it.name) }
                .sortedBy { it.relativeTo(dir).path }
            if (filtered.isEmpty()) return@register "(no matching entries)"

            val output = filtered.take(MAX_LIST_ENTRIES).joinToString("\n") { entry ->
                val rel = entry.relativeTo(dir).path
                if (entry.isDirectory) "$rel/" else rel
            }
            if (filtered.size > MAX_LIST_ENTRIES) "$output\n... (${filtered.size - MAX_LIST_ENTRIES} more entries)" else output
        }
    }

    private fun formatShellResult(result: ShellResult): String = buildString {
        if (result.stdout.isNotEmpty()) {
            appendLine("stdout:")
            appendLine(truncateOutput(result.stdout.trimEnd()))
        }
        if (result.stderr.isNotEmpty()) {
            appendLine("stderr:")
            appendLine(truncateOutput(result.stderr.trimEnd()))
        }
        append("exit_code: ${result.exitCode}")
    }

    private fun truncateOutput(text: String): String {
        if (text.length <= MAX_OUTPUT_CHARS) return text
        return "${text.take(MAX_OUTPUT_CHARS)}\n... [truncated ${text.length - MAX_OUTPUT_CHARS} chars]"
    }

    private fun globToRegex(glob: String): Regex = Regex(buildString {
        append('^')
        for (ch in glob) {
            when (ch) {
                '*' -> append(".*")
                '?' -> append('.')
                '.', '(', ')', '+', '|', '^', '$', '@', '%', '[', ']', '{', '}', '\\' -> append('\\').append(ch)
                else -> append(ch)
            }
        }
        append('$')
    })

    private fun prop(type: String, description: String): JSONObject =
        JSONObject().put("type", type).put("description", description)

    private fun buildSchema(properties: Map<String, JSONObject>, required: List<String>): JSONObject {
        val propsObj = JSONObject()
        properties.forEach { (key, value) -> propsObj.put(key, value) }
        return JSONObject().put("type", "object").put("properties", propsObj).put("required", JSONArray(required))
    }
}
