package com.dsh.native_.engine

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharsetDecoder
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Callback interface for receiving streaming tokens, tool lifecycle events,
 * turn completions, and errors from [AgentEngine].
 */
interface AgentListener {
    fun onStreamToken(token: String)
    fun onReasoningToken(token: String) {}
    fun onToolCallStart(name: String, id: String)
    fun onToolCallResult(id: String, result: String, success: Boolean)
    fun onTurnComplete(response: String)
    fun onError(error: String)
}

/**
 * Represents a tool invocation requested by the model.
 */
data class ToolCall(
    val id: String,
    val name: String,
    val arguments: String
)

/**
 * Represents a single message in the conversation history.
 */
data class Message(
    val role: String,
    val content: String? = null,
    val toolCalls: List<ToolCall>? = null,
    val toolCallId: String? = null,
    val name: String? = null,
    val reasoningContent: String? = null
)

/**
 * Schema definition for a callable tool registered with [AgentEngine].
 */
data class ToolDefinition(
    val name: String,
    val description: String,
    val parameters: JSONObject
)

/**
 * Configuration parameters for [AgentEngine].
 */
data class EngineConfig(
    val apiUrl: String,
    val apiKey: String,
    val model: String,
    val maxTokens: Int = 8192,
    val temperature: Double = 0.0,
    val systemPrompt: String = "",
    val topP: Double = 1.0,
    val maxContextTokens: Int = 65536,
    val maxToolIterations: Int = 40,
    val connectTimeoutMs: Int = 15_000,
    val readTimeoutMs: Int = 120_000,
    val includeUsage: Boolean = true,
    val demoMode: Boolean = false,
    val effortMode: String = "turbo"
)

/**
 * Snapshot of cumulative and most recent token usage metrics.
 */
data class TokenUsage(
    val promptTokens: Long,
    val completionTokens: Long,
    val totalTokens: Long,
    val lastPromptTokens: Long,
    val lastCompletionTokens: Long,
    val turnCount: Long
)

/**
 * Core AI agent loop engine built purely on JDK + Android SDK primitives.
 *
 * Manages streaming SSE calls to OpenAI/DeepSeek-compatible chat-completion APIs,
 * parallel tool execution via [CompletableFuture.allOf], context window truncation,
 * token tracking, HTTP keep-alive connection pooling, and cooperative cancellation.
 */
class AgentEngine(listener: AgentListener? = null) {

    private companion object {
        private const val STREAM_BUFFER_BYTES = 8192
        private const val CHAR_BUFFER_SIZE = 8192
        private const val INITIAL_RESPONSE_CAPACITY = 4096
        private const val INITIAL_LINE_CAPACITY = 1024
        private const val INITIAL_SSE_DATA_CAPACITY = 2048
        private const val INITIAL_PAYLOAD_CAPACITY = 16384
        private const val INITIAL_SCRATCH_CAPACITY = 512
        private const val ESTIMATED_CHARS_PER_TOKEN = 4
        private const val MESSAGE_TOKEN_OVERHEAD = 6

        init {
            // Enable HttpURLConnection internal KeepAliveCache socket pooling across turns.
            System.setProperty("http.keepAlive", "true")
            System.setProperty("http.maxConnections", "16")
        }
    }

    private class RegisteredTool(
        val definition: ToolDefinition,
        val serializedSchema: String,
        val executor: (JSONObject) -> String
    )

    private class ToolCallAccumulator {
        var index: Int = 0
        val id = StringBuilder(48)
        val name = StringBuilder(64)
        val arguments = StringBuilder(256)

        fun reset(newIndex: Int) {
            index = newIndex
            id.setLength(0)
            name.setLength(0)
            arguments.setLength(0)
        }

        fun toToolCall(): ToolCall {
            val resolvedId = if (id.isNotEmpty()) id.toString() else "call_$index"
            return ToolCall(
                id = resolvedId,
                name = name.toString(),
                arguments = if (arguments.isNotEmpty()) arguments.toString() else "{}"
            )
        }
    }

    private class ToolExecutionResult(
        val id: String,
        val name: String,
        val result: String,
        val success: Boolean
    )

    private class StreamTurnResult {
        var finishReason: String? = null
        var hasUsage: Boolean = false
        var promptTokens: Long = 0L
        var completionTokens: Long = 0L
        var totalTokens: Long = 0L
        var errorMessage: String? = null

        fun reset() {
            finishReason = null
            hasUsage = false
            promptTokens = 0L
            completionTokens = 0L
            totalTokens = 0L
            errorMessage = null
        }
    }

    private class EngineHttpException(
        val statusCode: Int,
        message: String
    ) : IOException("HTTP $statusCode: $message")

    private val listenerRef = AtomicReference<AgentListener?>(listener)

    @Volatile
    private var config = EngineConfig(
        apiUrl = "https://api.deepseek.com/v1/chat/completions",
        apiKey = "",
        model = "deepseek-chat",
        maxTokens = 4096,
        temperature = 0.7,
        systemPrompt = ""
    )

    private val configLock = Any()
    private val historyLock = Any()
    private val history = ArrayList<Message>(64)
    private val tools = ConcurrentHashMap<String, RegisteredTool>()

    @Volatile
    private var cachedEndpointUrl: String? = null

    @Volatile
    private var cachedUrl: URL? = null

    // Persistent thread pools reused across all turns.
    private val turnThreadCounter = AtomicInteger(1)
    private val toolThreadCounter = AtomicInteger(1)

    private val turnExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "dsh-agent-turn-${turnThreadCounter.getAndIncrement()}").apply {
            isDaemon = true
        }
    }

    private val toolExecutor: ExecutorService = ThreadPoolExecutor(
        2,
        maxOf(4, Runtime.getRuntime().availableProcessors()),
        60L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
        ThreadFactory { runnable ->
            Thread(runnable, "dsh-agent-tool-${toolThreadCounter.getAndIncrement()}").apply {
                isDaemon = true
            }
        }
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    // Cancellation & active resource tracking.
    private val nextRunId = AtomicLong(0L)
    private val cancelledUpToRunId = AtomicLong(0L)
    private val activeRunId = AtomicLong(0L)
    private val isProcessing = AtomicBoolean(false)
    private val activeTask = AtomicReference<Future<*>?>(null)
    private val activeConnection = AtomicReference<HttpURLConnection?>(null)
    private val activeToolFutures = CopyOnWriteArrayList<CompletableFuture<*>>()

    // Token usage counters.
    private val totalPromptTokens = AtomicLong(0L)
    private val totalCompletionTokens = AtomicLong(0L)
    private val totalTokensUsed = AtomicLong(0L)
    private val lastPromptTokens = AtomicLong(0L)
    private val lastCompletionTokens = AtomicLong(0L)
    private val completedTurns = AtomicLong(0L)

    // Pre-allocated hot-loop buffers (owned exclusively by the serialized turn thread).
    private val readByteArray = ByteArray(STREAM_BUFFER_BYTES)
    private val readByteBuffer: ByteBuffer = ByteBuffer.wrap(readByteArray)
    private val readCharBuffer: CharBuffer = CharBuffer.allocate(CHAR_BUFFER_SIZE)
    private val utf8Decoder: CharsetDecoder = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)

    private val responseBuilder = StringBuilder(INITIAL_RESPONSE_CAPACITY)
    private val reasoningBuilder = StringBuilder(2048)
    private val lineBuilder = StringBuilder(INITIAL_LINE_CAPACITY)
    private val sseDataBuilder = StringBuilder(INITIAL_SSE_DATA_CAPACITY)
    private val payloadBuilder = StringBuilder(INITIAL_PAYLOAD_CAPACITY)
    private val jsonStringScratch = StringBuilder(INITIAL_SCRATCH_CAPACITY)
    private val streamResult = StreamTurnResult()
    private val toolCallAccums = ArrayList<ToolCallAccumulator>(8).apply {
        repeat(4) { add(ToolCallAccumulator()) }
    }
    private var activeToolCallCount = 0
    private var lastFailSignature: String = ""
    private var consecutiveSameFailCount: Int = 0
    private val ansiEscapeRegex = Regex("\u001B\\[[;\\d]*[ -/]*[@-~]")

    /** Sets or replaces the [AgentListener]. */
    fun setListener(listener: AgentListener?) {
        listenerRef.set(listener)
    }

    /** Updates engine configuration and invalidates cached URL if endpoint changed. */
    fun configure(config: EngineConfig) {
        synchronized(configLock) {
            if (this.config.apiUrl != config.apiUrl) {
                cachedEndpointUrl = null
                cachedUrl = null
            }
            this.config = config
        }
        if (!config.demoMode && config.apiUrl.startsWith("https://")) {
            prewarmConnection()
        }
    }

    fun getConfig(): EngineConfig = synchronized(configLock) { config }

    fun getSystemPrompt(): String = synchronized(configLock) { config.systemPrompt }

    fun getStatus(): String = if (isProcessing.get()) "thinking" else "idle"

    fun setEffortMode(mode: String) {
        val m = mode.lowercase()
        synchronized(configLock) {
            config = when (m) {
                "fast" -> config.copy(effortMode = "fast", maxTokens = 2048, temperature = 0.0, maxToolIterations = 20)
                "deep" -> config.copy(effortMode = "deep", maxTokens = 16384, temperature = 0.2, maxToolIterations = 64)
                "turbo" -> config.copy(effortMode = "turbo", maxTokens = 8192, temperature = 0.0, maxToolIterations = 48)
                else -> config.copy(effortMode = "balanced", maxTokens = 4096, temperature = 0.3, maxToolIterations = 32)
            }
        }
    }

    fun getConfigJson(): String = synchronized(configLock) {
        JSONObject().apply {
            put("endpoint", config.apiUrl)
            put("apiUrl", config.apiUrl)
            put("apiKey", config.apiKey)
            put("model", config.model)
            put("temperature", config.temperature)
            put("topP", config.topP)
            put("maxTokens", config.maxTokens)
            put("systemPrompt", config.systemPrompt)
            put("demoMode", config.demoMode)
            put("effortMode", config.effortMode)
        }.toString()
    }

    fun updateConfigJson(json: String): Boolean {
        val obj = JSONObject(json)
        synchronized(configLock) {
            val rawUrl = obj.optString("endpoint", obj.optString("apiUrl", config.apiUrl)).trim()
            val normalizedUrl = normalizeCompletionsUrl(rawUrl)
            val newCfg = config.copy(
                apiUrl = normalizedUrl.ifEmpty { config.apiUrl },
                apiKey = if (obj.has("apiKey")) obj.optString("apiKey", config.apiKey) else config.apiKey,
                model = obj.optString("model", config.model).ifBlank { config.model },
                temperature = obj.optDouble("temperature", config.temperature),
                topP = obj.optDouble("topP", config.topP),
                maxTokens = obj.optInt("maxTokens", config.maxTokens).coerceIn(128, 65536),
                systemPrompt = if (obj.has("systemPrompt")) obj.optString("systemPrompt", config.systemPrompt) else config.systemPrompt,
                demoMode = if (obj.has("demoMode")) obj.optBoolean("demoMode", config.demoMode) else config.demoMode,
                effortMode = obj.optString("effortMode", config.effortMode)
            )
            configure(newCfg)
        }
        return true
    }

    private fun normalizeCompletionsUrl(raw: String): String {
        if (raw.isBlank() || raw.startsWith("mock://")) return raw
        val trimmed = raw.trimEnd('/')
        return if (trimmed.endsWith("/chat/completions")) trimmed
        else if (trimmed.endsWith("/v1")) "$trimmed/chat/completions"
        else "$trimmed/v1/chat/completions"
    }

    fun getHistoryJson(): String {
        val arr = JSONArray()
        synchronized(historyLock) {
            for (m in history) {
                arr.put(JSONObject().apply {
                    put("role", m.role)
                    put("content", m.content ?: "")
                    if (!m.reasoningContent.isNullOrEmpty()) put("reasoning", m.reasoningContent)
                    if (m.toolCallId != null) put("toolCallId", m.toolCallId)
                    if (m.name != null) put("name", m.name)
                })
            }
        }
        return arr.toString()
    }

    fun loadMessages(msgs: List<Message>) {
        synchronized(historyLock) {
            history.clear()
            history.addAll(msgs)
        }
    }

    /** Warms DNS + TCP/TLS socket pool in background to reduce first-token latency. */
    fun prewarmConnection() {
        val urlStr = synchronized(configLock) { config.apiUrl }
        if (urlStr.isBlank() || urlStr.startsWith("mock://")) return
        toolExecutor.execute {
            runCatching {
                val base = urlStr.substringBefore("/chat/completions").trimEnd('/') + "/models"
                val conn = (URL(base).openConnection() as HttpURLConnection).apply {
                    requestMethod = "HEAD"
                    connectTimeout = 4000
                    readTimeout = 4000
                    setRequestProperty("Connection", "keep-alive")
                }
                runCatching { conn.responseCode }
            }
        }
    }

    /** Live GET /models connectivity, latency, and auth probe. */
    fun testConnection(): String {
        val cfg = synchronized(configLock) { config }
        if (cfg.demoMode || cfg.apiUrl.startsWith("mock://")) {
            return JSONObject().put("ok", true).put("code", 200).put("latencyMs", 1)
                .put("models", 1).put("message", "Local Demo Mode active (offline)").toString()
        }
        val t0 = System.nanoTime()
        return try {
            val base = cfg.apiUrl.substringBefore("/chat/completions").trimEnd('/')
            val modelsUrl = "$base/models"
            val conn = (URL(modelsUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 8000
                if (cfg.apiKey.isNotBlank()) setRequestProperty("Authorization", "Bearer ${cfg.apiKey}")
            }
            val code = conn.responseCode
            val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
            val body = if (code in 200..299) readStreamToString(conn.inputStream) else readErrorStream(conn)
            var modelCount = 0
            if (code in 200..299) {
                runCatching { modelCount = JSONObject(body).optJSONArray("data")?.length() ?: 0 }
            }
            JSONObject().apply {
                put("ok", code in 200..299)
                put("code", code)
                put("latencyMs", ms)
                put("models", modelCount)
                put("url", modelsUrl)
                if (code !in 200..299) put("error", extractApiErrorMessage(body))
            }.toString()
        } catch (t: Throwable) {
            val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
            JSONObject().put("ok", false).put("code", 0).put("latencyMs", ms)
                .put("error", t.message ?: t.javaClass.simpleName).toString()
        }
    }

    /** Updates only the system prompt without modifying other configuration fields. */
    fun setSystemPrompt(prompt: String): Boolean {
        synchronized(configLock) {
            this.config = this.config.copy(systemPrompt = prompt)
        }
        return true
    }

    /**
     * Registers a tool with its JSON schema and execution handler.
     * The serialized tool JSON fragment is cached immediately to avoid
     * re-serializing schemas on every API request.
     */
    fun registerTool(tool: ToolDefinition, executor: (JSONObject) -> String) {
        val sb = StringBuilder(256)
        sb.append("{\"type\":\"function\",\"function\":{\"name\":\"")
        appendJsonEscaped(sb, tool.name)
        sb.append("\",\"description\":\"")
        appendJsonEscaped(sb, tool.description)
        sb.append("\",\"parameters\":")
        sb.append(tool.parameters.toString())
        sb.append("}}")
        tools[tool.name] = RegisteredTool(tool, sb.toString(), executor)
    }

    /** Removes a previously registered tool by name. */
    fun unregisterTool(name: String) {
        tools.remove(name)
    }

    /** Returns an immutable snapshot of the current conversation history. */
    fun getHistory(): List<Message> {
        synchronized(historyLock) {
            return ArrayList(history)
        }
    }

    /** Clears all conversation history messages. */
    fun clearHistory() {
        synchronized(historyLock) {
            history.clear()
        }
    }

    /** Returns current token usage statistics. */
    fun getTokenUsage(): TokenUsage = TokenUsage(
        promptTokens = totalPromptTokens.get(),
        completionTokens = totalCompletionTokens.get(),
        totalTokens = totalTokensUsed.get(),
        lastPromptTokens = lastPromptTokens.get(),
        lastCompletionTokens = lastCompletionTokens.get(),
        turnCount = completedTurns.get()
    )

    /** Resets accumulated token usage counters. */
    fun resetTokenUsage() {
        totalPromptTokens.set(0L)
        totalCompletionTokens.set(0L)
        totalTokensUsed.set(0L)
        lastPromptTokens.set(0L)
        lastCompletionTokens.set(0L)
        completedTurns.set(0L)
    }

    /**
     * Submits a user message and runs the full agent loop asynchronously on the engine's
     * serialized turn executor, delivering progress and completion via [AgentListener].
     */
    fun processMessage(userMessage: String) {
        val runId = nextRunId.incrementAndGet()
        val future = turnExecutor.submit {
            runAgentLoop(userMessage, runId)
        }
        activeTask.set(future)
    }

    /**
     * Cancels any currently running or queued agent operation, closing active HTTP sockets
     * and interrupting in-flight parallel tool executions.
     */
    fun cancel() {
        val watermark = nextRunId.get()
        updateMax(cancelledUpToRunId, watermark)

        activeConnection.getAndSet(null)?.let { conn ->
            try {
                conn.disconnect()
            } catch (_: Throwable) {
            }
        }

        for (future in activeToolFutures) {
            future.cancel(true)
        }
        activeTask.getAndSet(null)?.cancel(true)
    }

    /**
     * Releases background thread pools. Call when the owning component is destroyed.
     */
    fun shutdown() {
        cancel()
        turnExecutor.shutdownNow()
        toolExecutor.shutdownNow()
    }

    private fun isRunCancelled(runId: Long): Boolean {
        return runId <= cancelledUpToRunId.get() || Thread.currentThread().isInterrupted
    }

    private fun updateMax(target: AtomicLong, value: Long) {
        while (true) {
            val current = target.get()
            if (current >= value || target.compareAndSet(current, value)) {
                return
            }
        }
    }

    private fun runAgentLoop(userMessage: String, runId: Long) {
        if (isRunCancelled(runId)) {
            return
        }

        activeRunId.set(runId)
        isProcessing.set(true)
        lastFailSignature = ""
        consecutiveSameFailCount = 0
        try {
            synchronized(historyLock) {
                history.add(Message(role = "user", content = userMessage))
            }

            val currentConfig = synchronized(configLock) { config }
            if (currentConfig.demoMode || currentConfig.apiUrl.startsWith("mock://") ||
                (currentConfig.apiKey.isBlank() && userMessage.startsWith("/demo", ignoreCase = true))
            ) {
                runDemoTurn(userMessage, runId)
                return
            }
            if (currentConfig.apiKey.isBlank()) {
                listenerRef.get()?.onError("API key not configured. Open Settings to add a key or enable Demo Mode.")
                return
            }

            val maxIterations = currentConfig.maxToolIterations.coerceAtLeast(1)
            for (iteration in 0 until maxIterations) {
                if (isRunCancelled(runId)) {
                    listenerRef.get()?.onError("Operation cancelled.")
                    return
                }

                val activeConfig = synchronized(configLock) { config }
                val contextSnapshot = prepareContextSnapshot(activeConfig)

                executeStreamingCall(activeConfig, contextSnapshot, runId)

                if (isRunCancelled(runId)) {
                    listenerRef.get()?.onError("Operation cancelled.")
                    return
                }

                streamResult.errorMessage?.let { err ->
                    listenerRef.get()?.onError(err)
                    return
                }

                recordTokenUsage(activeConfig, contextSnapshot)

                if (activeToolCallCount > 0) {
                    val toolCalls = ArrayList<ToolCall>(activeToolCallCount)
                    for (i in 0 until activeToolCallCount) {
                        toolCalls.add(toolCallAccums[i].toToolCall())
                    }

                    val assistantContent = if (responseBuilder.isEmpty()) null else responseBuilder.toString()
                    val reasoningText = if (reasoningBuilder.isEmpty()) null else reasoningBuilder.toString()
                    val assistantMsg = Message(
                        role = "assistant",
                        content = assistantContent,
                        toolCalls = toolCalls,
                        reasoningContent = reasoningText
                    )

                    val results = executeToolCallsParallel(toolCalls, runId)
                    if (results == null || isRunCancelled(runId)) {
                        listenerRef.get()?.onError("Operation cancelled.")
                        return
                    }

                    // Append assistant tool-call message and its tool responses atomically so
                    // cancellation never leaves orphaned tool_calls in conversation history.
                    synchronized(historyLock) {
                        history.add(assistantMsg)
                        for (res in results) {
                            history.add(
                                Message(
                                    role = "tool",
                                    content = res.result,
                                    toolCallId = res.id,
                                    name = res.name
                                )
                            )
                        }
                    }
                } else {
                    val finalText = responseBuilder.toString()
                    val reasoningText = if (reasoningBuilder.isEmpty()) null else reasoningBuilder.toString()
                    synchronized(historyLock) {
                        history.add(Message(role = "assistant", content = finalText, reasoningContent = reasoningText))
                    }
                    completedTurns.incrementAndGet()
                    listenerRef.get()?.onTurnComplete(finalText)
                    return
                }
            }

            listenerRef.get()?.onError("Exceeded maximum tool iterations ($maxIterations).")
        } catch (e: CancellationException) {
            listenerRef.get()?.onError("Operation cancelled.")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            listenerRef.get()?.onError("Operation cancelled.")
        } catch (e: Exception) {
            if (isRunCancelled(runId)) {
                listenerRef.get()?.onError("Operation cancelled.")
            } else {
                listenerRef.get()?.onError(e.message ?: e.javaClass.simpleName)
            }
        } finally {
            activeConnection.getAndSet(null)?.let { conn ->
                try {
                    conn.disconnect()
                } catch (_: Throwable) {
                }
            }
            activeRunId.compareAndSet(runId, 0L)
            isProcessing.set(false)
        }
    }

    /**
     * Builds a context-window-compliant message list and truncates oldest atomic turns
     * from [history] if the estimated token count exceeds the configured budget.
     */
    private fun prepareContextSnapshot(cfg: EngineConfig): List<Message> {
        val toolOverheadTokens = estimateRegisteredToolsTokens()
        val systemTokens = if (cfg.systemPrompt.isNotEmpty()) {
            estimateTextTokens(cfg.systemPrompt) + MESSAGE_TOKEN_OVERHEAD
        } else {
            0
        }
        val availableBudget = (cfg.maxContextTokens - cfg.maxTokens - toolOverheadTokens - systemTokens)
            .coerceAtLeast(1024)

        synchronized(historyLock) {
            if (history.isEmpty()) return emptyList()

            var totalEstimated = 0
            for (i in 0 until history.size) {
                totalEstimated += estimateMessageTokens(history[i])
            }

            if (totalEstimated > availableBudget) {
                // Always keep at least the latest user turn (or latest logical group).
                while (totalEstimated > availableBudget && history.size > 1) {
                    val groupEnd = findFirstLogicalGroupEnd(history)
                    if (groupEnd >= history.size) {
                        break
                    }
                    var removedTokens = 0
                    for (i in 0 until groupEnd) {
                        removedTokens += estimateMessageTokens(history[i])
                    }
                    history.subList(0, groupEnd).clear()
                    totalEstimated -= removedTokens
                }
            }

            return ArrayList(history)
        }
    }

    /**
     * Finds the exclusive end index of the oldest logical message group so we never
     * orphan `role="tool"` responses from their `assistant(tool_calls)` message.
     */
    private fun findFirstLogicalGroupEnd(messages: List<Message>): Int {
        if (messages.isEmpty()) return 0
        val first = messages[0]
        var idx = 1
        if (first.role == "assistant" && !first.toolCalls.isNullOrEmpty()) {
            while (idx < messages.size && messages[idx].role == "tool") {
                idx++
            }
        } else if (first.role == "user") {
            // Keep dropping single user message if next is another user or final assistant,
            // or if next is an assistant tool-call chain that has already completed.
            return 1
        }
        return idx
    }

    private fun estimateRegisteredToolsTokens(): Int {
        var total = 0
        for (tool in tools.values) {
            total += estimateTextTokens(tool.serializedSchema)
        }
        return total
    }

    private fun estimateMessageTokens(msg: Message): Int {
        var chars = 0
        msg.content?.let { chars += it.length }
        msg.name?.let { chars += it.length }
        msg.toolCalls?.let { calls ->
            for (i in 0 until calls.size) {
                val c = calls[i]
                chars += c.id.length + c.name.length + c.arguments.length + 16
            }
        }
        return (chars / ESTIMATED_CHARS_PER_TOKEN) + MESSAGE_TOKEN_OVERHEAD
    }

    private fun estimateTextTokens(text: String): Int {
        return (text.length / ESTIMATED_CHARS_PER_TOKEN) + 1
    }

    private fun recordTokenUsage(cfg: EngineConfig, contextMessages: List<Message>) {
        val prompt: Long
        val completion: Long
        val total: Long

        if (streamResult.hasUsage) {
            prompt = streamResult.promptTokens
            completion = streamResult.completionTokens
            total = if (streamResult.totalTokens > 0L) streamResult.totalTokens else prompt + completion
        } else {
            var estPrompt = if (cfg.systemPrompt.isNotEmpty()) estimateTextTokens(cfg.systemPrompt) else 0
            for (i in 0 until contextMessages.size) {
                estPrompt += estimateMessageTokens(contextMessages[i])
            }
            estPrompt += estimateRegisteredToolsTokens()
            var estCompletion = estimateTextTokens(responseBuilder.toString())
            for (i in 0 until activeToolCallCount) {
                val acc = toolCallAccums[i]
                estCompletion += (acc.name.length + acc.arguments.length) / ESTIMATED_CHARS_PER_TOKEN + 4
            }
            prompt = estPrompt.toLong()
            completion = estCompletion.toLong()
            total = prompt + completion
        }

        lastPromptTokens.set(prompt)
        lastCompletionTokens.set(completion)
        totalPromptTokens.addAndGet(prompt)
        totalCompletionTokens.addAndGet(completion)
        totalTokensUsed.addAndGet(total)
    }

    private fun resolveEndpointUrl(apiUrl: String): URL {
        val existing = cachedUrl
        if (existing != null && cachedEndpointUrl == apiUrl) {
            return existing
        }
        val parsed = URL(apiUrl)
        cachedEndpointUrl = apiUrl
        cachedUrl = parsed
        return parsed
    }

    private fun executeStreamingCall(
        cfg: EngineConfig,
        messages: List<Message>,
        runId: Long
    ) {
        responseBuilder.setLength(0)
        reasoningBuilder.setLength(0)
        lineBuilder.setLength(0)
        sseDataBuilder.setLength(0)
        streamResult.reset()
        activeToolCallCount = 0

        val bodyBytes = buildRequestPayload(cfg, messages)
        val url = resolveEndpointUrl(cfg.apiUrl)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            doInput = true
            useCaches = false
            connectTimeout = cfg.connectTimeoutMs
            readTimeout = cfg.readTimeoutMs
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "text/event-stream")
            setRequestProperty("Connection", "keep-alive")
            if (cfg.apiKey.isNotEmpty()) {
                setRequestProperty("Authorization", "Bearer ${cfg.apiKey}")
            }
            setFixedLengthStreamingMode(bodyBytes.size)
        }

        activeConnection.set(conn)
        try {
            if (isRunCancelled(runId)) {
                conn.disconnect()
                return
            }

            conn.outputStream.use { out ->
                out.write(bodyBytes)
                out.flush()
            }

            val status = conn.responseCode
            if (status !in 200..299) {
                val errorBody = readErrorStream(conn)
                conn.disconnect()
                throw EngineHttpException(status, extractApiErrorMessage(errorBody))
            }

            val contentType = conn.contentType ?: ""
            BufferedInputStream(conn.inputStream, STREAM_BUFFER_BYTES).use { stream ->
                if (contentType.contains("application/json", ignoreCase = true) &&
                    !contentType.contains("text/event-stream", ignoreCase = true)
                ) {
                    readNonStreamingJsonResponse(stream)
                } else {
                    readSseStream(stream, runId)
                }
            }
        } catch (e: IOException) {
            if (isRunCancelled(runId)) {
                return
            }
            conn.disconnect()
            throw e
        } finally {
            // Do NOT call conn.disconnect() on normal completion so HttpURLConnection's
            // KeepAliveCache retains the underlying socket for reuse across turns.
            activeConnection.compareAndSet(conn, null)
        }
    }

    private fun buildRequestPayload(cfg: EngineConfig, messages: List<Message>): ByteArray {
        val sb = payloadBuilder
        sb.setLength(0)
        sb.append("{\"model\":\"")
        appendJsonEscaped(sb, cfg.model)
        sb.append("\",\"stream\":true,\"temperature\":")
        sb.append(cfg.temperature)
        sb.append(",\"top_p\":")
        sb.append(cfg.topP)
        sb.append(",\"max_tokens\":")
        sb.append(cfg.maxTokens)

        if (cfg.includeUsage) {
            sb.append(",\"stream_options\":{\"include_usage\":true}")
        }

        sb.append(",\"messages\":[")
        var wroteMessage = false
        if (cfg.systemPrompt.isNotEmpty()) {
            sb.append("{\"role\":\"system\",\"content\":\"")
            appendJsonEscaped(sb, cfg.systemPrompt)
            sb.append("\"}")
            wroteMessage = true
        }

        for (i in 0 until messages.size) {
            if (wroteMessage) sb.append(',')
            appendMessageJson(sb, messages[i])
            wroteMessage = true
        }
        sb.append(']')

        if (tools.isNotEmpty()) {
            sb.append(",\"tools\":[")
            var firstTool = true
            for (registered in tools.values) {
                if (!firstTool) sb.append(',')
                sb.append(registered.serializedSchema)
                firstTool = false
            }
            sb.append("],\"tool_choice\":\"auto\"")
        }

        sb.append('}')
        return sb.toString().toByteArray(StandardCharsets.UTF_8)
    }

    private fun appendMessageJson(sb: StringBuilder, msg: Message) {
        sb.append("{\"role\":\"")
        appendJsonEscaped(sb, msg.role)
        sb.append('"')

        if (msg.content != null) {
            sb.append(",\"content\":\"")
            appendJsonEscaped(sb, msg.content)
            sb.append('"')
        } else if (msg.role == "assistant" && !msg.toolCalls.isNullOrEmpty()) {
            sb.append(",\"content\":null")
        }

        if (msg.role == "assistant" && !msg.toolCalls.isNullOrEmpty() && !msg.reasoningContent.isNullOrEmpty()) {
            sb.append(",\"reasoning_content\":\"")
            appendJsonEscaped(sb, msg.reasoningContent)
            sb.append('"')
        }

        if (msg.toolCallId != null) {
            sb.append(",\"tool_call_id\":\"")
            appendJsonEscaped(sb, msg.toolCallId)
            sb.append('"')
        }

        if (msg.name != null) {
            sb.append(",\"name\":\"")
            appendJsonEscaped(sb, msg.name)
            sb.append('"')
        }

        val calls = msg.toolCalls
        if (!calls.isNullOrEmpty()) {
            sb.append(",\"tool_calls\":[")
            for (i in 0 until calls.size) {
                if (i > 0) sb.append(',')
                val tc = calls[i]
                sb.append("{\"id\":\"")
                appendJsonEscaped(sb, tc.id)
                sb.append("\",\"type\":\"function\",\"function\":{\"name\":\"")
                appendJsonEscaped(sb, tc.name)
                sb.append("\",\"arguments\":\"")
                appendJsonEscaped(sb, tc.arguments)
                sb.append("\"}}")
            }
            sb.append(']')
        }

        sb.append('}')
    }

    /**
     * Reads SSE events directly from [stream] using a pre-allocated [ByteArray] buffer
     * and incremental UTF-8 [CharsetDecoder], avoiding per-line String allocations.
     */
    private fun readSseStream(stream: InputStream, runId: Long) {
        utf8Decoder.reset()
        readByteBuffer.clear()
        readCharBuffer.clear()
        lineBuilder.setLength(0)
        sseDataBuilder.setLength(0)

        var streamDone = false
        while (!streamDone && !isRunCancelled(runId)) {
            val offset = readByteBuffer.position()
            val bytesRead = stream.read(readByteArray, offset, readByteArray.size - offset)
            if (bytesRead == -1) {
                readByteBuffer.flip()
                decodeBufferToLines(endOfInput = true) {
                    streamDone = true
                }
                utf8Decoder.flush(readCharBuffer)
                drainCharBufferToLines { streamDone = true }
                if (lineBuilder.isNotEmpty()) {
                    trimTrailingCr(lineBuilder)
                    if (processSseLine(lineBuilder)) {
                        streamDone = true
                    }
                    lineBuilder.setLength(0)
                }
                if (!streamDone && sseDataBuilder.isNotEmpty()) {
                    parseSseChunkIncremental(sseDataBuilder)
                    sseDataBuilder.setLength(0)
                }
                break
            }

            readByteBuffer.limit(offset + bytesRead)
            readByteBuffer.position(0)
            decodeBufferToLines(endOfInput = false) {
                streamDone = true
            }
            readByteBuffer.compact()
        }
    }

    private inline fun decodeBufferToLines(endOfInput: Boolean, onDone: () -> Unit) {
        while (true) {
            val result = utf8Decoder.decode(readByteBuffer, readCharBuffer, endOfInput)
            drainCharBufferToLines(onDone)
            if (result.isOverflow) {
                continue
            }
            break
        }
    }

    private inline fun drainCharBufferToLines(onDone: () -> Unit) {
        readCharBuffer.flip()
        val limit = readCharBuffer.limit()
        var i = readCharBuffer.position()
        while (i < limit) {
            val ch = readCharBuffer.get(i++)
            if (ch == '\n') {
                trimTrailingCr(lineBuilder)
                if (processSseLine(lineBuilder)) {
                    onDone()
                    readCharBuffer.clear()
                    return
                }
                lineBuilder.setLength(0)
            } else {
                lineBuilder.append(ch)
            }
        }
        readCharBuffer.clear()
    }

    private fun trimTrailingCr(sb: StringBuilder) {
        val len = sb.length
        if (len > 0 && sb[len - 1] == '\r') {
            sb.setLength(len - 1)
        }
    }

    /**
     * Processes a single SSE line. Returns true if `[DONE]` was received.
     */
    private fun processSseLine(line: StringBuilder): Boolean {
        if (line.isEmpty()) {
            if (sseDataBuilder.isNotEmpty()) {
                parseSseChunkIncremental(sseDataBuilder)
                sseDataBuilder.setLength(0)
            }
            return false
        }

        if (line[0] == ':') {
            return false
        }

        if (startsWithAscii(line, "data:")) {
            var start = 5
            val len = line.length
            if (start < len && line[start] == ' ') {
                start++
            }
            if (regionEqualsAscii(line, start, "[DONE]")) {
                if (sseDataBuilder.isNotEmpty()) {
                    parseSseChunkIncremental(sseDataBuilder)
                    sseDataBuilder.setLength(0)
                }
                return true
            }
            if (sseDataBuilder.isNotEmpty()) {
                sseDataBuilder.append('\n')
            }
            sseDataBuilder.append(line, start, len)
        }
        return false
    }

    private fun readNonStreamingJsonResponse(stream: InputStream) {
        val raw = readStreamToString(stream)
        if (raw.isBlank()) return
        try {
            val root = JSONObject(raw)
            root.optJSONObject("error")?.let { errObj ->
                streamResult.errorMessage = errObj.optString("message", raw)
                return
            }
            root.optJSONObject("usage")?.let { usageObj ->
                streamResult.hasUsage = true
                streamResult.promptTokens = usageObj.optLong("prompt_tokens", 0L)
                streamResult.completionTokens = usageObj.optLong("completion_tokens", 0L)
                streamResult.totalTokens = usageObj.optLong("total_tokens", 0L)
            }
            val choices = root.optJSONArray("choices") ?: return
            if (choices.length() == 0) return
            val choice = choices.getJSONObject(0)
            val msg = choice.optJSONObject("message") ?: return
            if (!msg.isNull("content")) {
                val content = msg.optString("content", "")
                if (content.isNotEmpty()) {
                    responseBuilder.append(content)
                    listenerRef.get()?.onStreamToken(content)
                }
            }
            val tcArray = msg.optJSONArray("tool_calls")
            if (tcArray != null) {
                for (i in 0 until tcArray.length()) {
                    val tcObj = tcArray.getJSONObject(i)
                    val acc = getOrInitToolAccumulator(i)
                    acc.id.append(tcObj.optString("id", "call_$i"))
                    val fnObj = tcObj.optJSONObject("function")
                    if (fnObj != null) {
                        acc.name.append(fnObj.optString("name", ""))
                        acc.arguments.append(fnObj.optString("arguments", ""))
                    }
                }
            }
        } catch (e: JSONException) {
            streamResult.errorMessage = "Malformed JSON response: ${e.message}"
        }
    }

    /**
     * Incrementally scans an SSE JSON chunk directly from [CharSequence] without building
     * `JSONObject` / `JSONArray` DOM trees per streamed token.
     */
    private fun parseSseChunkIncremental(json: CharSequence) {
        val len = json.length
        var pos = skipWs(json, 0, len)
        if (pos >= len || json[pos] != '{') return
        pos++

        while (pos < len) {
            pos = skipWs(json, pos, len)
            if (pos >= len) return
            val ch = json[pos]
            if (ch == '}') return
            if (ch == ',') {
                pos++
                continue
            }
            if (ch != '"') return

            pos = readJsonStringIntoScratch(json, pos, len)
            pos = skipWs(json, pos, len)
            if (pos >= len || json[pos] != ':') return
            pos = skipWs(json, pos + 1, len)

            when {
                regionEqualsAscii(jsonStringScratch, 0, "choices") -> {
                    pos = parseChoicesArray(json, pos, len)
                }
                regionEqualsAscii(jsonStringScratch, 0, "usage") -> {
                    pos = parseUsageObject(json, pos, len)
                }
                regionEqualsAscii(jsonStringScratch, 0, "error") -> {
                    pos = parseErrorObject(json, pos, len)
                }
                else -> {
                    pos = skipJsonValue(json, pos, len)
                }
            }
        }
    }

    private fun parseChoicesArray(json: CharSequence, startPos: Int, len: Int): Int {
        var pos = skipWs(json, startPos, len)
        if (pos >= len || json[pos] != '[') return skipJsonValue(json, pos, len)
        pos++

        while (pos < len) {
            pos = skipWs(json, pos, len)
            if (pos >= len) return pos
            val ch = json[pos]
            if (ch == ']') return pos + 1
            if (ch == ',') {
                pos++
                continue
            }
            if (ch == '{') {
                pos = parseChoiceObject(json, pos, len)
            } else {
                pos = skipJsonValue(json, pos, len)
            }
        }
        return pos
    }

    private fun parseChoiceObject(json: CharSequence, startPos: Int, len: Int): Int {
        var pos = startPos + 1
        while (pos < len) {
            pos = skipWs(json, pos, len)
            if (pos >= len) return pos
            val ch = json[pos]
            if (ch == '}') return pos + 1
            if (ch == ',') {
                pos++
                continue
            }
            if (ch != '"') return skipToClosingBrace(json, pos, len)

            pos = readJsonStringIntoScratch(json, pos, len)
            pos = skipWs(json, pos, len)
            if (pos >= len || json[pos] != ':') return pos
            pos = skipWs(json, pos + 1, len)

            when {
                regionEqualsAscii(jsonStringScratch, 0, "delta") -> {
                    pos = parseDeltaObject(json, pos, len)
                }
                regionEqualsAscii(jsonStringScratch, 0, "finish_reason") -> {
                    if (pos < len && json[pos] == '"') {
                        pos = readJsonStringIntoScratch(json, pos, len)
                        if (jsonStringScratch.isNotEmpty()) {
                            streamResult.finishReason = jsonStringScratch.toString()
                        }
                    } else {
                        pos = skipJsonValue(json, pos, len)
                    }
                }
                else -> {
                    pos = skipJsonValue(json, pos, len)
                }
            }
        }
        return pos
    }

    private fun parseDeltaObject(json: CharSequence, startPos: Int, len: Int): Int {
        var pos = skipWs(json, startPos, len)
        if (pos >= len || json[pos] != '{') return skipJsonValue(json, pos, len)
        pos++

        while (pos < len) {
            pos = skipWs(json, pos, len)
            if (pos >= len) return pos
            val ch = json[pos]
            if (ch == '}') return pos + 1
            if (ch == ',') {
                pos++
                continue
            }
            if (ch != '"') return skipToClosingBrace(json, pos, len)

            pos = readJsonStringIntoScratch(json, pos, len)
            pos = skipWs(json, pos, len)
            if (pos >= len || json[pos] != ':') return pos
            pos = skipWs(json, pos + 1, len)

            when {
                regionEqualsAscii(jsonStringScratch, 0, "content") -> {
                    if (pos < len && json[pos] == '"') {
                        pos = readJsonStringIntoScratch(json, pos, len)
                        if (jsonStringScratch.isNotEmpty()) {
                            responseBuilder.append(jsonStringScratch)
                            listenerRef.get()?.onStreamToken(jsonStringScratch.toString())
                        }
                    } else {
                        pos = skipJsonValue(json, pos, len)
                    }
                }
                regionEqualsAscii(jsonStringScratch, 0, "reasoning_content") -> {
                    if (pos < len && json[pos] == '"') {
                        pos = readJsonStringIntoScratch(json, pos, len)
                        if (jsonStringScratch.isNotEmpty()) {
                            val tok = jsonStringScratch.toString()
                            reasoningBuilder.append(tok)
                            listenerRef.get()?.onReasoningToken(tok)
                        }
                    } else {
                        pos = skipJsonValue(json, pos, len)
                    }
                }
                regionEqualsAscii(jsonStringScratch, 0, "tool_calls") -> {
                    pos = parseToolCallsDeltaArray(json, pos, len)
                }
                regionEqualsAscii(jsonStringScratch, 0, "function_call") -> {
                    pos = parseFunctionCallDeltaObject(json, pos, len, targetIndex = 0)
                }
                else -> {
                    pos = skipJsonValue(json, pos, len)
                }
            }
        }
        return pos
    }

    private fun parseToolCallsDeltaArray(json: CharSequence, startPos: Int, len: Int): Int {
        var pos = skipWs(json, startPos, len)
        if (pos >= len || json[pos] != '[') return skipJsonValue(json, pos, len)
        pos++

        while (pos < len) {
            pos = skipWs(json, pos, len)
            if (pos >= len) return pos
            val ch = json[pos]
            if (ch == ']') return pos + 1
            if (ch == ',') {
                pos++
                continue
            }
            if (ch == '{') {
                pos = parseSingleToolCallDelta(json, pos, len)
            } else {
                pos = skipJsonValue(json, pos, len)
            }
        }
        return pos
    }

    private fun parseSingleToolCallDelta(json: CharSequence, startPos: Int, len: Int): Int {
        var pos = startPos + 1
        var index = 0
        var fnStartPos = -1
        var pendingId: String? = null

        while (pos < len) {
            pos = skipWs(json, pos, len)
            if (pos >= len) return pos
            val ch = json[pos]
            if (ch == '}') {
                if (pendingId != null) {
                    getOrInitToolAccumulator(index).id.append(pendingId)
                }
                if (fnStartPos >= 0) {
                    parseFunctionCallDeltaObject(json, fnStartPos, len, index)
                }
                return pos + 1
            }
            if (ch == ',') {
                pos++
                continue
            }
            if (ch != '"') return skipToClosingBrace(json, pos, len)

            pos = readJsonStringIntoScratch(json, pos, len)
            pos = skipWs(json, pos, len)
            if (pos >= len || json[pos] != ':') return pos
            pos = skipWs(json, pos + 1, len)

            when {
                regionEqualsAscii(jsonStringScratch, 0, "index") -> {
                    val nextPos = readJsonLong(json, pos, len)
                    index = parsedNumberValue.toInt().coerceAtLeast(0)
                    pos = nextPos
                }
                regionEqualsAscii(jsonStringScratch, 0, "id") -> {
                    if (pos < len && json[pos] == '"') {
                        pos = readJsonStringIntoScratch(json, pos, len)
                        if (jsonStringScratch.isNotEmpty()) {
                            // Delay resolving accumulator until index is known if id arrives first.
                            pendingId = jsonStringScratch.toString()
                        }
                    } else {
                        pos = skipJsonValue(json, pos, len)
                    }
                }
                regionEqualsAscii(jsonStringScratch, 0, "function") -> {
                    // Record position so index is always resolved before appending function fields.
                    fnStartPos = pos
                    pos = skipJsonValue(json, pos, len)
                }
                else -> {
                    pos = skipJsonValue(json, pos, len)
                }
            }
        }
        return pos
    }

    private fun parseFunctionCallDeltaObject(
        json: CharSequence,
        startPos: Int,
        len: Int,
        targetIndex: Int
    ): Int {
        var pos = skipWs(json, startPos, len)
        if (pos >= len || json[pos] != '{') return skipJsonValue(json, pos, len)
        pos++

        val acc = getOrInitToolAccumulator(targetIndex)
        while (pos < len) {
            pos = skipWs(json, pos, len)
            if (pos >= len) return pos
            val ch = json[pos]
            if (ch == '}') return pos + 1
            if (ch == ',') {
                pos++
                continue
            }
            if (ch != '"') return skipToClosingBrace(json, pos, len)

            pos = readJsonStringIntoScratch(json, pos, len)
            pos = skipWs(json, pos, len)
            if (pos >= len || json[pos] != ':') return pos
            pos = skipWs(json, pos + 1, len)

            when {
                regionEqualsAscii(jsonStringScratch, 0, "name") -> {
                    if (pos < len && json[pos] == '"') {
                        pos = readJsonStringIntoScratch(json, pos, len)
                        acc.name.append(jsonStringScratch)
                    } else {
                        pos = skipJsonValue(json, pos, len)
                    }
                }
                regionEqualsAscii(jsonStringScratch, 0, "arguments") -> {
                    if (pos < len && json[pos] == '"') {
                        pos = readJsonStringIntoScratch(json, pos, len)
                        acc.arguments.append(jsonStringScratch)
                    } else {
                        pos = skipJsonValue(json, pos, len)
                    }
                }
                else -> {
                    pos = skipJsonValue(json, pos, len)
                }
            }
        }
        return pos
    }

    private fun parseUsageObject(json: CharSequence, startPos: Int, len: Int): Int {
        var pos = skipWs(json, startPos, len)
        if (pos >= len || json[pos] != '{') return skipJsonValue(json, pos, len)
        pos++

        streamResult.hasUsage = true
        while (pos < len) {
            pos = skipWs(json, pos, len)
            if (pos >= len) return pos
            val ch = json[pos]
            if (ch == '}') return pos + 1
            if (ch == ',') {
                pos++
                continue
            }
            if (ch != '"') return skipToClosingBrace(json, pos, len)

            pos = readJsonStringIntoScratch(json, pos, len)
            pos = skipWs(json, pos, len)
            if (pos >= len || json[pos] != ':') return pos
            pos = skipWs(json, pos + 1, len)

            when {
                regionEqualsAscii(jsonStringScratch, 0, "prompt_tokens") -> {
                    pos = readJsonLong(json, pos, len)
                    streamResult.promptTokens = parsedNumberValue
                }
                regionEqualsAscii(jsonStringScratch, 0, "completion_tokens") -> {
                    pos = readJsonLong(json, pos, len)
                    streamResult.completionTokens = parsedNumberValue
                }
                regionEqualsAscii(jsonStringScratch, 0, "total_tokens") -> {
                    pos = readJsonLong(json, pos, len)
                    streamResult.totalTokens = parsedNumberValue
                }
                else -> {
                    pos = skipJsonValue(json, pos, len)
                }
            }
        }
        return pos
    }

    private fun parseErrorObject(json: CharSequence, startPos: Int, len: Int): Int {
        var pos = skipWs(json, startPos, len)
        if (pos >= len || json[pos] != '{') {
            if (pos < len && json[pos] == '"') {
                pos = readJsonStringIntoScratch(json, pos, len)
                streamResult.errorMessage = jsonStringScratch.toString()
                return pos
            }
            return skipJsonValue(json, pos, len)
        }
        pos++
        while (pos < len) {
            pos = skipWs(json, pos, len)
            if (pos >= len) return pos
            val ch = json[pos]
            if (ch == '}') return pos + 1
            if (ch == ',') {
                pos++
                continue
            }
            if (ch != '"') return skipToClosingBrace(json, pos, len)

            pos = readJsonStringIntoScratch(json, pos, len)
            pos = skipWs(json, pos, len)
            if (pos >= len || json[pos] != ':') return pos
            pos = skipWs(json, pos + 1, len)

            if (regionEqualsAscii(jsonStringScratch, 0, "message") && pos < len && json[pos] == '"') {
                pos = readJsonStringIntoScratch(json, pos, len)
                streamResult.errorMessage = jsonStringScratch.toString()
            } else {
                pos = skipJsonValue(json, pos, len)
            }
        }
        return pos
    }

    private fun getOrInitToolAccumulator(index: Int): ToolCallAccumulator {
        while (toolCallAccums.size <= index) {
            toolCallAccums.add(ToolCallAccumulator())
        }
        while (activeToolCallCount <= index) {
            toolCallAccums[activeToolCallCount].reset(activeToolCallCount)
            activeToolCallCount++
        }
        return toolCallAccums[index]
    }

    /**
     * Executes all requested tool calls in parallel via [toolExecutor] and joins with
     * [CompletableFuture.allOf], preserving tool call ordering in returned results.
     */
    private fun executeToolCallsParallel(
        toolCalls: List<ToolCall>,
        runId: Long
    ): List<ToolExecutionResult>? {
        val listener = listenerRef.get()
        for (i in 0 until toolCalls.size) {
            val call = toolCalls[i]
            listener?.onToolCallStart(call.name, call.id)
        }

        val futures = Array(toolCalls.size) { idx ->
            val call = toolCalls[idx]
            val future = CompletableFuture.supplyAsync({
                executeSingleTool(call, runId)
            }, toolExecutor)
            activeToolFutures.add(future)
            future
        }

        return try {
            CompletableFuture.allOf(*futures).join()
            if (isRunCancelled(runId)) {
                null
            } else {
                val results = ArrayList<ToolExecutionResult>(futures.size)
                for (i in 0 until futures.size) {
                    val res = futures[i].get()
                    listenerRef.get()?.onToolCallResult(res.id, res.result, res.success)
                    results.add(res)
                }
                results
            }
        } catch (_: CancellationException) {
            null
        } catch (e: CompletionException) {
            if (isRunCancelled(runId) || e.cause is InterruptedException) null else throw e
        } finally {
            for (future in futures) {
                activeToolFutures.remove(future)
            }
        }
    }

    private fun executeSingleTool(call: ToolCall, runId: Long): ToolExecutionResult {
        if (isRunCancelled(runId)) {
            return ToolExecutionResult(call.id, call.name, "{\"error\":\"Cancelled\"}", false)
        }

        val registered = tools[call.name]
            ?: return ToolExecutionResult(
                id = call.id,
                name = call.name,
                result = "{\"error\":\"Unknown tool: ${escapeForJsonString(call.name)}\"}",
                success = false
            )

        val argsJson = try {
            val rawArgs = call.arguments.trim()
            if (rawArgs.isEmpty()) JSONObject() else JSONObject(rawArgs)
        } catch (e: JSONException) {
            return ToolExecutionResult(
                id = call.id,
                name = call.name,
                result = "{\"error\":\"Invalid JSON arguments: ${escapeForJsonString(e.message ?: "parse error")}\"}",
                success = false
            )
        }

        return try {
            val rawOutput = registered.executor.invoke(argsJson)
            val isErr = rawOutput.startsWith("Error:")
            val compacted = compactToolOutput(rawOutput, 16_000)
            val finalOutput = applyLoopGuard(call.name, call.arguments, isErr, compacted)
            ToolExecutionResult(call.id, call.name, finalOutput, !isErr)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            ToolExecutionResult(call.id, call.name, "{\"error\":\"Interrupted\"}", false)
        } catch (t: Throwable) {
            ToolExecutionResult(
                id = call.id,
                name = call.name,
                result = "{\"error\":\"${escapeForJsonString(t.message ?: t.javaClass.simpleName)}\"}",
                success = false
            )
        }
    }

    private fun compactToolOutput(raw: String, maxChars: Int): String {
        val clean = ansiEscapeRegex.replace(raw, "")
        if (clean.length <= maxChars) return clean
        val headLen = (maxChars * 0.65).toInt()
        val tailLen = maxChars - headLen - 64
        val dropped = clean.length - headLen - tailLen
        return "${clean.take(headLen)}\n\n... [DSH compacted $dropped chars] ...\n\n${clean.takeLast(tailLen)}"
    }

    @Synchronized
    private fun applyLoopGuard(name: String, args: String, isError: Boolean, output: String): String {
        if (!isError) {
            lastFailSignature = ""
            consecutiveSameFailCount = 0
            return output
        }
        val sig = "$name::$args"
        if (sig == lastFailSignature) {
            consecutiveSameFailCount++
            if (consecutiveSameFailCount >= 2) {
                return "$output\n\n[DSH LOOP GUARD]: Identical call '$name' failed $consecutiveSameFailCount times consecutively. Change arguments or inspect state before retrying."
            }
        } else {
            lastFailSignature = sig
            consecutiveSameFailCount = 1
        }
        return output
    }

    /** Offline zero-network demo loop executing real native C/shell tools locally. */
    private fun runDemoTurn(userMessage: String, runId: Long) {
        val listener = listenerRef.get()
        val intro = "Running **DSH Native 0.1.3** in offline Local Demo Mode (real C JNI & persistent shell pool active).\n\n"
        listener?.onStreamToken(intro)

        val demoCalls = mutableListOf<ToolCall>()
        if (tools.containsKey("device_info")) {
            demoCalls.add(ToolCall("demo_dev", "device_info", "{}"))
        }
        if (tools.containsKey("bash")) {
            val safeCmd = if (userMessage.startsWith("/")) "uname -a && id && pwd && ls -la" else "uname -a && id && echo 'Native C Shell Pool Active'"
            demoCalls.add(ToolCall("demo_sh", "bash", JSONObject().put("command", safeCmd).toString()))
        }

        val summary = StringBuilder(intro)
        if (demoCalls.isNotEmpty()) {
            val results = executeToolCallsParallel(demoCalls, runId)
            if (results != null) {
                summary.append("### Live Native Verification\n")
                for (r in results) {
                    val line = "- **${r.name}** completed (`${r.result.length}` chars)\n"
                    summary.append(line)
                    listener?.onStreamToken(line)
                }
            }
        }
        val outro = "\nTip: Enter your DeepSeek/OpenAI API key in **Settings** (and disable Demo Mode) to switch from local execution to live AI turns."
        summary.append(outro)
        listener?.onStreamToken(outro)

        val finalText = summary.toString()
        synchronized(historyLock) {
            history.add(Message(role = "assistant", content = finalText))
        }
        completedTurns.incrementAndGet()
        listener?.onTurnComplete(finalText)
    }

    // ---- Low-allocation JSON & stream helpers ----

    private var parsedNumberValue: Long = 0L

    private fun skipWs(cs: CharSequence, start: Int, len: Int): Int {
        var pos = start
        while (pos < len) {
            when (cs[pos]) {
                ' ', '\t', '\r', '\n' -> pos++
                else -> return pos
            }
        }
        return pos
    }

    private fun readJsonStringIntoScratch(cs: CharSequence, quotePos: Int, len: Int): Int {
        jsonStringScratch.setLength(0)
        var pos = quotePos + 1
        while (pos < len) {
            val ch = cs[pos++]
            if (ch == '"') {
                return pos
            }
            if (ch == '\\') {
                if (pos >= len) return pos
                when (val esc = cs[pos++]) {
                    '"' -> jsonStringScratch.append('"')
                    '\\' -> jsonStringScratch.append('\\')
                    '/' -> jsonStringScratch.append('/')
                    'b' -> jsonStringScratch.append('\b')
                    'f' -> jsonStringScratch.append('\u000C')
                    'n' -> jsonStringScratch.append('\n')
                    'r' -> jsonStringScratch.append('\r')
                    't' -> jsonStringScratch.append('\t')
                    'u' -> {
                        if (pos + 4 <= len) {
                            val codeUnit = parseHex4(cs, pos)
                            pos += 4
                            if (codeUnit >= 0) {
                                jsonStringScratch.append(codeUnit.toChar())
                            }
                        }
                    }
                    else -> jsonStringScratch.append(esc)
                }
            } else {
                jsonStringScratch.append(ch)
            }
        }
        return pos
    }

    private fun parseHex4(cs: CharSequence, pos: Int): Int {
        var value = 0
        for (i in 0 until 4) {
            val c = cs[pos + i]
            val digit = when (c) {
                in '0'..'9' -> c.code - '0'.code
                in 'a'..'f' -> c.code - 'a'.code + 10
                in 'A'..'F' -> c.code - 'A'.code + 10
                else -> return -1
            }
            value = (value shl 4) or digit
        }
        return value
    }

    private fun readJsonLong(cs: CharSequence, startPos: Int, len: Int): Int {
        var pos = skipWs(cs, startPos, len)
        if (pos >= len) {
            parsedNumberValue = 0L
            return pos
        }
        var negative = false
        if (cs[pos] == '-') {
            negative = true
            pos++
        }
        var value = 0L
        while (pos < len) {
            val c = cs[pos]
            if (c in '0'..'9') {
                value = value * 10L + (c.code - '0'.code)
                pos++
            } else {
                break
            }
        }
        // Skip fractional/exponent suffix if present on numeric fields.
        while (pos < len) {
            val c = cs[pos]
            if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-' || c in '0'..'9') {
                pos++
            } else {
                break
            }
        }
        parsedNumberValue = if (negative) -value else value
        return pos
    }

    private fun skipJsonValue(cs: CharSequence, startPos: Int, len: Int): Int {
        var pos = skipWs(cs, startPos, len)
        if (pos >= len) return pos
        return when (cs[pos]) {
            '"' -> skipJsonString(cs, pos, len)
            '{' -> skipComposite(cs, pos, len, '{', '}')
            '[' -> skipComposite(cs, pos, len, '[', ']')
            else -> {
                while (pos < len) {
                    val c = cs[pos]
                    if (c == ',' || c == '}' || c == ']' || c <= ' ') break
                    pos++
                }
                pos
            }
        }
    }

    private fun skipJsonString(cs: CharSequence, quotePos: Int, len: Int): Int {
        var pos = quotePos + 1
        while (pos < len) {
            val c = cs[pos++]
            if (c == '\\') {
                if (pos < len) pos++
            } else if (c == '"') {
                return pos
            }
        }
        return pos
    }

    private fun skipComposite(
        cs: CharSequence,
        startPos: Int,
        len: Int,
        openChar: Char,
        closeChar: Char
    ): Int {
        var pos = startPos + 1
        var depth = 1
        while (pos < len && depth > 0) {
            val c = cs[pos]
            when (c) {
                '"' -> pos = skipJsonString(cs, pos, len)
                openChar -> {
                    depth++
                    pos++
                }
                closeChar -> {
                    depth--
                    pos++
                }
                else -> pos++
            }
        }
        return pos
    }

    private fun skipToClosingBrace(cs: CharSequence, startPos: Int, len: Int): Int {
        var pos = startPos
        while (pos < len && cs[pos] != '}') {
            pos++
        }
        return if (pos < len) pos + 1 else len
    }

    private fun startsWithAscii(cs: CharSequence, prefix: String): Boolean {
        if (cs.length < prefix.length) return false
        for (i in 0 until prefix.length) {
            if (cs[i] != prefix[i]) return false
        }
        return true
    }

    private fun regionEqualsAscii(cs: CharSequence, offset: Int, target: String): Boolean {
        if (offset + target.length != cs.length) return false
        for (i in 0 until target.length) {
            if (cs[offset + i] != target[i]) return false
        }
        return true
    }

    private fun appendJsonEscaped(sb: StringBuilder, value: String) {
        for (i in 0 until value.length) {
            when (val c = value[i]) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (c.code < 0x20) {
                        sb.append("\\u00")
                        val hex = "0123456789abcdef"
                        sb.append(hex[(c.code ushr 4) and 0xF])
                        sb.append(hex[c.code and 0xF])
                    } else {
                        sb.append(c)
                    }
                }
            }
        }
    }

    private fun escapeForJsonString(value: String): String {
        val sb = StringBuilder(value.length + 16)
        appendJsonEscaped(sb, value)
        return sb.toString()
    }

    private fun readErrorStream(conn: HttpURLConnection): String {
        val stream = conn.errorStream ?: return ""
        return stream.use { readStreamToString(it) }
    }

    private fun readStreamToString(stream: InputStream): String {
        val sb = StringBuilder(512)
        val buf = ByteArray(2048)
        val bb = ByteBuffer.wrap(buf)
        val cb = CharBuffer.allocate(2048)
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)

        while (true) {
            val offset = bb.position()
            val n = stream.read(buf, offset, buf.size - offset)
            if (n == -1) {
                bb.flip()
                decoder.decode(bb, cb, true)
                decoder.flush(cb)
                cb.flip()
                sb.append(cb)
                break
            }
            bb.limit(offset + n)
            bb.position(0)
            while (true) {
                val res = decoder.decode(bb, cb, false)
                cb.flip()
                sb.append(cb)
                cb.clear()
                if (!res.isOverflow) break
            }
            bb.compact()
        }
        return sb.toString()
    }

    private fun extractApiErrorMessage(raw: String): String {
        if (raw.isBlank()) return "Empty error response"
        return try {
            val obj = JSONObject(raw)
            obj.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() } ?: raw
        } catch (_: JSONException) {
            raw
        }
    }
}
