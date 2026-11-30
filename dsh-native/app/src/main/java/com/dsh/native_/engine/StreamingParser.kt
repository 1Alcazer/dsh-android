package com.dsh.native_.engine

import org.json.JSONObject
import org.json.JSONArray
import java.util.concurrent.ConcurrentHashMap

/**
 * High-performance SSE (Server-Sent Events) parser for OpenAI/DeepSeek streaming API.
 * Optimized for minimal GC pressure with StringBuilder pooling and incremental parsing.
 */

data class StreamEvent(val type: String, val data: String)

data class ToolCallDelta(
    val index: Int,
    val id: String?,
    val name: String?,
    val arguments: String?
)

data class ChatDelta(
    val content: String?,
    val toolCalls: List<ToolCallDelta>?,
    val finishReason: String?,
    val role: String? = null
)

class StreamingParser {
    // Line buffer for handling partial lines across byte chunks
    private val lineBuffer = StringBuilder(512)
    // Data buffer for multi-line data fields within a single event
    private val dataBuffer = StringBuilder(2048)
    // Event type for current SSE event
    private var eventType: String = "message"
    
    // Accumulate tool call arguments across deltas (they arrive in fragments)
    private val toolCallAccumulators = ConcurrentHashMap<Int, ToolCallAccumulator>()
    
    // Pre-allocated reusable objects to reduce GC pressure
    private val reusableDeltas = ArrayList<ChatDelta>(4)
    
    private class ToolCallAccumulator {
        var id: String? = null
        var name: String = ""
        var arguments = StringBuilder(1024)
        
        fun appendName(fragment: String) { name += fragment }
        fun appendArguments(fragment: String) { arguments.append(fragment) }
        fun getArguments(): String = arguments.toString()
    }
    
    /**
     * Feed raw bytes from the HTTP response stream.
     * Returns a list of parsed ChatDeltas (may be empty if data is incomplete).
     */
    fun feedBytes(bytes: ByteArray, offset: Int, length: Int): List<ChatDelta> {
        reusableDeltas.clear()
        val str = String(bytes, offset, length, Charsets.UTF_8)
        
        for (ch in str) {
            if (ch == '\n') {
                val line = lineBuffer.toString()
                lineBuffer.setLength(0)
                processLine(line)?.let { reusableDeltas.add(it) }
            } else if (ch != '\r') {
                lineBuffer.append(ch)
            }
        }
        
        return ArrayList(reusableDeltas)
    }
    
    /**
     * Feed a single complete line from the SSE stream.
     */
    fun feedLine(line: String): ChatDelta? {
        return processLine(line)
    }
    
    /**
     * Process a single SSE line according to the SSE specification.
     */
    private fun processLine(line: String): ChatDelta? {
        // Empty line = end of event, dispatch it
        if (line.isEmpty()) {
            if (dataBuffer.isNotEmpty()) {
                val data = dataBuffer.toString()
                dataBuffer.setLength(0)
                val type = eventType
                eventType = "message"
                return parseEventData(data)
            }
            return null
        }
        
        // Comment lines (start with ':')
        if (line.startsWith(':')) return null
        
        // Parse field:value
        val colonIdx = line.indexOf(':')
        if (colonIdx < 0) {
            // Field with no value
            when (line) {
                "data" -> dataBuffer.append('\n')
            }
            return null
        }
        
        val field = line.substring(0, colonIdx)
        // Value starts after colon, skip one optional space
        val valueStart = if (colonIdx + 1 < line.length && line[colonIdx + 1] == ' ') colonIdx + 2 else colonIdx + 1
        val value = if (valueStart < line.length) line.substring(valueStart) else ""
        
        when (field) {
            "data" -> {
                if (dataBuffer.isNotEmpty()) dataBuffer.append('\n')
                dataBuffer.append(value)
            }
            "event" -> eventType = value
            "id" -> { /* We don't need event IDs for this use case */ }
            "retry" -> { /* Reconnection time, not needed */ }
        }
        
        return null
    }
    
    /**
     * Parse the JSON data from an SSE event into a ChatDelta.
     */
    private fun parseEventData(data: String): ChatDelta? {
        // Check for stream termination
        if (data.trim() == "[DONE]") {
            return ChatDelta(content = null, toolCalls = null, finishReason = "stop")
        }
        
        return try {
            val json = JSONObject(data)
            val choices = json.optJSONArray("choices")
            if (choices == null || choices.length() == 0) return null
            
            val choice = choices.getJSONObject(0)
            val finishReason = if (choice.isNull("finish_reason")) null else choice.optString("finish_reason", "")
            val delta = choice.optJSONObject("delta") ?: return null
            
            val content = if (delta.isNull("content")) null else delta.optString("content", "")
            val role = if (delta.isNull("role")) null else delta.optString("role", "")
            
            // Parse tool calls
            val toolCallsJson = delta.optJSONArray("tool_calls")
            val toolCalls = if (toolCallsJson != null && toolCallsJson.length() > 0) {
                parseToolCallDeltas(toolCallsJson)
            } else null
            
            ChatDelta(
                content = if (content.isNullOrEmpty()) null else content,
                toolCalls = toolCalls,
                finishReason = if (finishReason.isNullOrEmpty() || finishReason == "null") null else finishReason,
                role = if (role.isNullOrEmpty()) null else role
            )
        } catch (e: Exception) {
            // Malformed JSON, skip
            null
        }
    }
    
    /**
     * Parse tool call deltas, accumulating fragments across multiple events.
     */
    private fun parseToolCallDeltas(toolCallsJson: JSONArray): List<ToolCallDelta> {
        val deltas = ArrayList<ToolCallDelta>(toolCallsJson.length())
        
        for (i in 0 until toolCallsJson.length()) {
            val tc = toolCallsJson.getJSONObject(i)
            val index = tc.optInt("index", 0)
            val id = if (tc.isNull("id")) null else tc.optString("id", "")
            val function = tc.optJSONObject("function")
            val name = if (function == null || function.isNull("name")) null else function.optString("name", "")
            val arguments = if (function == null || function.isNull("arguments")) null else function.optString("arguments", "")
            
            // Accumulate fragments
            val acc = toolCallAccumulators.getOrPut(index) { ToolCallAccumulator() }
            if (id != null && id.isNotEmpty()) acc.id = id
            if (name != null && name.isNotEmpty()) acc.appendName(name)
            if (arguments != null) acc.appendArguments(arguments)
            
            deltas.add(ToolCallDelta(
                index = index,
                id = if (id.isNullOrEmpty()) null else id,
                name = if (name.isNullOrEmpty()) null else name,
                arguments = arguments
            ))
        }
        
        return deltas
    }
    
    /**
     * Get the accumulated tool call data for a given index.
     * Call this after receiving a finish_reason to get the complete tool call.
     */
    private fun getAccumulatedToolCall(index: Int): ToolCallAccumulator? {
        return toolCallAccumulators[index]
    }
    
    /**
     * Get all accumulated tool calls (complete data assembled from fragments).
     */
    fun getAllAccumulatedToolCalls(): List<Triple<String?, String, String>> {
        return toolCallAccumulators.entries.sortedBy { it.key }.map { (_, acc) ->
            Triple(acc.id, acc.name, acc.getArguments())
        }
    }
    
    /**
     * Reset parser state for a new streaming response.
     */
    fun reset() {
        lineBuffer.setLength(0)
        dataBuffer.setLength(0)
        eventType = "message"
        toolCallAccumulators.clear()
        reusableDeltas.clear()
    }
    
    /**
     * Check if any tool calls have been accumulated (indicates function calling mode).
     */
    fun hasToolCalls(): Boolean = toolCallAccumulators.isNotEmpty()
}
