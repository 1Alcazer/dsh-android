package com.dsh.native_.tools

import com.dsh.native_.engine.ToolDefinition
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class ToolResult(
    val name: String,
    val callId: String,
    val output: String,
    val success: Boolean,
    val executionTimeMs: Long
)

data class ToolMetrics(
    val callCount: Long,
    val totalTimeMs: Long,
    val errorCount: Long,
    val avgTimeMs: Double
)

/**
 * Thread-safe native tool registry managing tool definitions, execution,
 * parallel invocation, enable/disable state, and per-tool call metrics.
 */
class ToolRegistry @JvmOverloads constructor(
    private val executorService: ExecutorService = Executors.newFixedThreadPool(
        Runtime.getRuntime().availableProcessors().coerceAtLeast(4),
        DaemonThreadFactory()
    )
) {

    private data class ToolEntry(
        val name: String,
        val description: String,
        val parameters: JSONObject,
        val executor: (JSONObject) -> String,
        val enabled: AtomicBoolean = AtomicBoolean(true)
    )

    private class MutableMetrics {
        val callCount = AtomicLong(0L)
        val totalTimeMs = AtomicLong(0L)
        val errorCount = AtomicLong(0L)

        fun record(durationMs: Long, success: Boolean) {
            callCount.incrementAndGet()
            totalTimeMs.addAndGet(durationMs)
            if (!success) errorCount.incrementAndGet()
        }

        fun snapshot(): ToolMetrics {
            val calls = callCount.get()
            val total = totalTimeMs.get()
            val avg = if (calls > 0L) total.toDouble() / calls.toDouble() else 0.0
            return ToolMetrics(calls, total, errorCount.get(), avg)
        }
    }

    private class DaemonThreadFactory : ThreadFactory {
        private val counter = AtomicInteger(1)
        override fun newThread(r: Runnable): Thread =
            Thread(r, "dsh-tool-${counter.getAndIncrement()}").apply { isDaemon = true }
    }

    private val tools = ConcurrentHashMap<String, ToolEntry>()
    private val metrics = ConcurrentHashMap<String, MutableMetrics>()

    fun register(
        name: String,
        description: String,
        parameters: JSONObject,
        executor: (JSONObject) -> String
    ) {
        require(name.isNotBlank()) { "Tool name must not be blank" }
        tools[name] = ToolEntry(name, description, parameters, executor)
        metrics.putIfAbsent(name, MutableMetrics())
    }

    fun unregister(name: String) {
        tools.remove(name)
    }

    fun getRegisteredTools(): List<ToolDefinition> =
        tools.values
            .filter { it.enabled.get() }
            .sortedBy { it.name }
            .map { ToolDefinition(it.name, it.description, it.parameters) }

    fun execute(name: String, arguments: String): ToolResult {
        val callId = "call_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        val entry = tools[name]
            ?: return ToolResult(name, callId, "Error: Tool '$name' is not registered", false, 0L)

        val toolMetrics = metrics.computeIfAbsent(name) { MutableMetrics() }
        if (!entry.enabled.get()) {
            toolMetrics.record(0L, success = false)
            return ToolResult(name, callId, "Error: Tool '$name' is disabled", false, 0L)
        }

        val startNs = System.nanoTime()
        return try {
            val argsJson = if (arguments.isBlank()) JSONObject() else JSONObject(arguments)
            val resultOutput = entry.executor(argsJson)
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            val ok = !resultOutput.startsWith("Error:")
            toolMetrics.record(elapsedMs, success = ok)
            ToolResult(name, callId, resultOutput, ok, elapsedMs)
        } catch (e: Exception) {
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            toolMetrics.record(elapsedMs, success = false)
            val msg = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            ToolResult(name, callId, "Error executing tool '$name': $msg", false, elapsedMs)
        }
    }

    fun executeParallel(calls: List<Pair<String, String>>): List<ToolResult> {
        if (calls.isEmpty()) return emptyList()
        if (calls.size == 1) return listOf(execute(calls[0].first, calls[0].second))

        val futures = calls.map { (name, args) ->
            executorService.submit(Callable { execute(name, args) })
        }

        return calls.indices.map { index ->
            val name = calls[index].first
            try {
                futures[index].get()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                ToolResult(name, "call_interrupted_$index", "Error: Tool '$name' execution interrupted", false, 0L)
            } catch (e: ExecutionException) {
                val msg = e.cause?.message ?: e.message ?: "Unknown execution failure"
                ToolResult(name, "call_error_$index", "Error executing tool '$name': $msg", false, 0L)
            }
        }
    }

    fun getToolDefinitions(): JSONArray {
        val definitions = JSONArray()
        tools.values
            .asSequence()
            .filter { it.enabled.get() }
            .sortedBy { it.name }
            .forEach { entry ->
                val functionObj = JSONObject()
                    .put("name", entry.name)
                    .put("description", entry.description)
                    .put("parameters", entry.parameters)
                definitions.put(
                    JSONObject()
                        .put("type", "function")
                        .put("function", functionObj)
                )
            }
        return definitions
    }

    fun isRegistered(name: String): Boolean = tools.containsKey(name)

    fun setEnabled(name: String, enabled: Boolean) {
        tools[name]?.enabled?.set(enabled)
    }

    fun getMetrics(): Map<String, ToolMetrics> =
        metrics.mapValues { (_, value) -> value.snapshot() }

    fun getMetricsJson(): JSONObject {
        val snap = getMetrics()
        var totalCalls = 0L
        var totalTime = 0L
        var totalErrors = 0L
        val perTool = JSONObject()
        for ((name, m) in snap) {
            totalCalls += m.callCount
            totalTime += m.totalTimeMs
            totalErrors += m.errorCount
            perTool.put(name, JSONObject().apply {
                put("calls", m.callCount)
                put("totalMs", m.totalTimeMs)
                put("avgMs", String.format("%.2f", m.avgTimeMs))
                put("errors", m.errorCount)
            })
        }
        val avgMs = if (totalCalls > 0) (totalTime.toDouble() / totalCalls).toLong() else 0L
        val successRate = if (totalCalls > 0) (((totalCalls - totalErrors) * 100.0) / totalCalls).toInt() else 100
        return JSONObject().apply {
            put("calls", totalCalls)
            put("errors", totalErrors)
            put("avgMs", avgMs)
            put("successRate", successRate)
            put("tools", perTool)
        }
    }

    fun shutdown() {
        executorService.shutdown()
    }
}
