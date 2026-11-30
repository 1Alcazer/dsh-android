package com.dsh.native_.engine

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class Session(
    val id: String = UUID.randomUUID().toString(),
    var title: String = "New Session",
    val createdAt: Long = System.currentTimeMillis(),
    var lastActiveAt: Long = createdAt,
    var messageCount: Int = 0,
    var config: EngineConfig,
    val messages: MutableList<Message> = mutableListOf()
)

data class SessionSummary(
    val id: String,
    val title: String,
    val createdAt: Long,
    val lastActiveAt: Long,
    val messageCount: Int,
    val preview: String
)

/**
 * Manages conversation sessions with `session.json` metadata and append-only `messages.jsonl`.
 * Uses direct explicit JSON serialization (zero reflection overhead, R8/Android-safe).
 */
class SessionManager(private val sessionsDir: File) {

    companion object {
        private const val META_FILE = "session.json"
        private const val MESSAGES_FILE = "messages.jsonl"
        private const val LOCK_FILE = ".lock"
        private const val ACTIVE_FILE = ".active"
        private const val BUFFER_SIZE = 8192
        private const val AUTO_SAVE_MESSAGES = 3
        private const val AUTO_SAVE_INTERVAL_MS = 8_000L
        private const val PREVIEW_LEN = 100

        fun defaultConfig() = EngineConfig(
            apiUrl = "https://api.deepseek.com/v1/chat/completions",
            apiKey = "",
            model = "deepseek-chat",
            maxTokens = 8192,
            temperature = 0.0
        )
    }

    private val threadLocks = ConcurrentHashMap<String, ReentrantLock>()
    private val writers = ConcurrentHashMap<String, BufferedWriter>()
    private val persistedCounts = ConcurrentHashMap<String, Int>()
    private val lastSavedCounts = ConcurrentHashMap<String, Int>()
    private val lastSavedTimes = ConcurrentHashMap<String, Long>()
    private val activeLock = ReentrantLock()
    @Volatile private var activeSessionId: String? = null

    init {
        if (!sessionsDir.exists()) sessionsDir.mkdirs()
        File(sessionsDir, ACTIVE_FILE).takeIf { it.isFile }?.let {
            activeSessionId = it.readText(Charsets.UTF_8).trim().ifEmpty { null }
        }
    }

    fun createSession(config: EngineConfig = defaultConfig(), title: String = "New Session", customId: String? = null): Session {
        val now = System.currentTimeMillis()
        val id = customId?.let(::sanitizeId) ?: UUID.randomUUID().toString()
        val session = Session(id = id, title = title, createdAt = now, lastActiveAt = now, config = config)
        saveSession(session)
        setActiveSession(session.id)
        return session
    }

    fun loadSession(id: String): Session? {
        val safeId = sanitizeId(id) ?: return null
        val dir = File(sessionsDir, safeId)
        val metaFile = File(dir, META_FILE).takeIf { it.isFile } ?: return null
        return withSessionLock(safeId, dir) {
            writers[safeId]?.flush()
            val meta = JSONObject(metaFile.readText(Charsets.UTF_8))
            val config = configFromJson(meta.optJSONObject("config"))
            val messages = mutableListOf<Message>()
            File(dir, MESSAGES_FILE).takeIf { it.isFile }?.let { file ->
                BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8), BUFFER_SIZE).use { r ->
                    r.forEachLine { line ->
                        line.trim().takeIf { it.isNotEmpty() }?.let {
                            runCatching { messages.add(messageFromJson(JSONObject(it))) }
                        }
                    }
                }
            }
            val now = System.currentTimeMillis()
            persistedCounts[safeId] = messages.size
            lastSavedCounts[safeId] = messages.size
            lastSavedTimes[safeId] = now
            Session(
                id = meta.optString("id", safeId),
                title = meta.optString("title", "Untitled"),
                createdAt = meta.optLong("createdAt", now),
                lastActiveAt = meta.optLong("lastActiveAt", now),
                messageCount = messages.size,
                config = config,
                messages = messages
            )
        }
    }

    fun saveSession(session: Session) {
        val safeId = sanitizeId(session.id) ?: throw IllegalArgumentException("Invalid session id: ${session.id}")
        val dir = File(sessionsDir, safeId).apply { if (!exists()) mkdirs() }
        withSessionLock(safeId, dir) {
            val now = System.currentTimeMillis()
            session.lastActiveAt = now
            session.messageCount = session.messages.size
            syncMessagesLocked(safeId, dir, session.messages, flush = true)
            writeMetadataLocked(dir, session)
            lastSavedCounts[safeId] = session.messages.size
            lastSavedTimes[safeId] = now
        }
    }

    fun deleteSession(id: String): Boolean {
        val safeId = sanitizeId(id) ?: return false
        val dir = File(sessionsDir, safeId).takeIf { it.exists() } ?: return false
        threadLocks.computeIfAbsent(safeId) { ReentrantLock() }.withLock {
            closeWriterLocked(safeId)
            persistedCounts.remove(safeId)
            lastSavedCounts.remove(safeId)
            lastSavedTimes.remove(safeId)
            dir.deleteRecursively()
        }
        activeLock.withLock {
            if (activeSessionId == safeId) {
                activeSessionId = null
                File(sessionsDir, ACTIVE_FILE).delete()
            }
        }
        return true
    }

    fun switchSession(id: String): Boolean {
        val safeId = sanitizeId(id) ?: return false
        if (!File(File(sessionsDir, safeId), META_FILE).isFile) return false
        setActiveSession(safeId)
        return true
    }

    fun clearCurrentSession() {
        val id = activeSessionId ?: return
        val s = loadSession(id) ?: return
        s.messages.clear()
        saveSession(s)
    }

    fun getSessionTitle(id: String): String =
        loadSession(id)?.title ?: "Untitled"

    fun setSessionTitle(id: String, title: String): Boolean {
        val s = loadSession(id) ?: return false
        s.title = title.ifBlank { "Untitled" }
        saveSession(s)
        return true
    }

    fun listSessions(): List<SessionSummary> {
        val dirs = sessionsDir.listFiles { f -> f.isDirectory && File(f, META_FILE).isFile } ?: return emptyList()
        return dirs.mapNotNull { dir ->
            runCatching {
                withSessionLock(dir.name, dir) {
                    writers[dir.name]?.flush()
                    val meta = JSONObject(File(dir, META_FILE).readText(Charsets.UTF_8))
                    val preview = readLastLine(File(dir, MESSAGES_FILE))?.let {
                        val j = JSONObject(it)
                        j.optString("content").ifEmpty { j.optString("text") }.replace('\n', ' ').trim().take(PREVIEW_LEN)
                    } ?: ""
                    SessionSummary(
                        id = meta.optString("id", dir.name),
                        title = meta.optString("title", "Untitled"),
                        createdAt = meta.optLong("createdAt", 0L),
                        lastActiveAt = meta.optLong("lastActiveAt", 0L),
                        messageCount = meta.optInt("messageCount", 0),
                        preview = preview
                    )
                }
            }.getOrNull()
        }.sortedByDescending { it.lastActiveAt }
    }

    fun listSessionsJson(): String {
        val arr = JSONArray()
        for (s in listSessions()) {
            arr.put(JSONObject().apply {
                put("id", s.id)
                put("name", s.title)
                put("title", s.title)
                put("createdAt", s.createdAt)
                put("lastActiveAt", s.lastActiveAt)
                put("messageCount", s.messageCount)
                put("preview", s.preview)
            })
        }
        return arr.toString()
    }

    fun getActiveSession(): Session? = activeSessionId?.let { loadSession(it) }

    fun getOrCreateActiveSession(config: EngineConfig = defaultConfig()): Session {
        return getActiveSession() ?: createSession(config, "Default")
    }

    fun setActiveSession(id: String) {
        val safeId = sanitizeId(id) ?: throw IllegalArgumentException("Invalid session id: $id")
        if (!File(File(sessionsDir, safeId), META_FILE).isFile) throw IllegalArgumentException("Session not found: $id")
        activeLock.withLock {
            activeSessionId = safeId
            File(sessionsDir, ACTIVE_FILE).writeText(safeId, Charsets.UTF_8)
        }
    }

    fun exportSession(id: String): String {
        val s = loadSession(id) ?: throw IllegalArgumentException("Session not found: $id")
        return JSONObject().apply {
            put("id", s.id); put("title", s.title); put("createdAt", s.createdAt)
            put("lastActiveAt", s.lastActiveAt); put("messageCount", s.messageCount)
            put("config", configToJson(s.config))
            put("messages", JSONArray().apply { s.messages.forEach { put(messageToJson(it)) } })
        }.toString(2)
    }

    fun importSession(json: String): Session {
        val root = JSONObject(json)
        val id = sanitizeId(root.optString("id", "")) ?: UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val arr = root.optJSONArray("messages") ?: JSONArray()
        val messages = MutableList(arr.length()) { i -> messageFromJson(arr.getJSONObject(i)) }
        val session = Session(
            id = id,
            title = root.optString("title", "Imported Session"),
            createdAt = root.optLong("createdAt", now),
            lastActiveAt = root.optLong("lastActiveAt", now),
            messageCount = messages.size,
            config = configFromJson(root.optJSONObject("config")),
            messages = messages
        )
        threadLocks.computeIfAbsent(id) { ReentrantLock() }.withLock {
            closeWriterLocked(id)
            File(File(sessionsDir, id), MESSAGES_FILE).delete()
            persistedCounts[id] = 0
        }
        saveSession(session)
        return session
    }

    fun autoSave(session: Session) {
        val safeId = sanitizeId(session.id) ?: return
        val dir = File(sessionsDir, safeId).apply { if (!exists()) mkdirs() }
        val now = System.currentTimeMillis()
        val delta = session.messages.size - (lastSavedCounts[safeId] ?: 0)
        val checkpoint = delta >= AUTO_SAVE_MESSAGES || (now - (lastSavedTimes[safeId] ?: 0L)) >= AUTO_SAVE_INTERVAL_MS
        withSessionLock(safeId, dir) {
            syncMessagesLocked(safeId, dir, session.messages, flush = checkpoint)
            if (checkpoint) {
                session.lastActiveAt = now
                session.messageCount = session.messages.size
                writeMetadataLocked(dir, session)
                lastSavedCounts[safeId] = session.messages.size
                lastSavedTimes[safeId] = now
            }
        }
    }

    fun flushAll() {
        writers.keys.toList().forEach { id ->
            threadLocks.computeIfAbsent(id) { ReentrantLock() }.withLock { writers[id]?.flush() }
        }
    }

    private fun <T> withSessionLock(id: String, dir: File, block: () -> T): T =
        threadLocks.computeIfAbsent(id) { ReentrantLock() }.withLock {
            if (!dir.exists()) dir.mkdirs()
            RandomAccessFile(File(dir, LOCK_FILE), "rw").channel.use { ch -> ch.lock().use { block() } }
        }

    private fun writeMetadataLocked(dir: File, s: Session) {
        val meta = JSONObject().apply {
            put("id", s.id); put("title", s.title); put("createdAt", s.createdAt)
            put("lastActiveAt", s.lastActiveAt); put("messageCount", s.messageCount)
            put("config", configToJson(s.config))
        }.toString(2)
        val tmp = File(dir, "$META_FILE.tmp")
        val target = File(dir, META_FILE)
        BufferedWriter(OutputStreamWriter(FileOutputStream(tmp), Charsets.UTF_8), BUFFER_SIZE).use { it.write(meta) }
        if (!tmp.renameTo(target)) { target.writeText(meta, Charsets.UTF_8); tmp.delete() }
    }

    private fun syncMessagesLocked(id: String, dir: File, messages: List<Message>, flush: Boolean) {
        val file = File(dir, MESSAGES_FILE)
        val persisted = persistedCounts[id] ?: countLines(file).also { persistedCounts[id] = it }
        if (messages.size < persisted) {
            closeWriterLocked(id)
            val tmp = File(dir, "$MESSAGES_FILE.tmp")
            BufferedWriter(OutputStreamWriter(FileOutputStream(tmp), Charsets.UTF_8), BUFFER_SIZE).use { w ->
                messages.forEach { w.write(messageToJson(it).toString()); w.newLine() }
            }
            if (!tmp.renameTo(file)) { tmp.copyTo(file, overwrite = true); tmp.delete() }
            persistedCounts[id] = messages.size
            return
        }
        if (messages.size > persisted) {
            val w = writers.computeIfAbsent(id) {
                BufferedWriter(OutputStreamWriter(FileOutputStream(file, true), Charsets.UTF_8), BUFFER_SIZE)
            }
            for (i in persisted until messages.size) { w.write(messageToJson(messages[i]).toString()); w.newLine() }
            persistedCounts[id] = messages.size
        }
        if (flush) writers[id]?.flush()
    }

    private fun closeWriterLocked(id: String) = writers.remove(id)?.runCatching { flush(); close() }

    private fun countLines(file: File): Int {
        if (!file.isFile) return 0
        var n = 0
        BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8), BUFFER_SIZE).use { r ->
            while (true) { val l = r.readLine() ?: break; if (l.isNotBlank()) n++ }
        }
        return n
    }

    private fun readLastLine(file: File): String? {
        if (!file.isFile || file.length() == 0L) return null
        RandomAccessFile(file, "r").use { raf ->
            var pos = raf.length() - 1
            while (pos >= 0 && raf.run { seek(pos); readByte().toInt() }.let { it == 10 || it == 13 }) pos--
            if (pos < 0) return null
            val end = pos + 1
            while (pos >= 0 && raf.run { seek(pos); readByte().toInt() != 10 }) pos--
            val bytes = ByteArray((end - (pos + 1)).toInt())
            raf.seek(pos + 1); raf.readFully(bytes)
            return String(bytes, Charsets.UTF_8).trim().ifEmpty { null }
        }
    }

    private fun sanitizeId(id: String): String? =
        id.trim().takeIf { it.isNotEmpty() && !it.contains('/') && !it.contains('\\') && !it.contains("..") }

    private fun configToJson(c: EngineConfig): JSONObject = JSONObject().apply {
        put("apiUrl", c.apiUrl); put("apiKey", c.apiKey); put("model", c.model)
        put("maxTokens", c.maxTokens); put("temperature", c.temperature)
        put("systemPrompt", c.systemPrompt); put("topP", c.topP)
        put("maxContextTokens", c.maxContextTokens); put("maxToolIterations", c.maxToolIterations)
        put("demoMode", c.demoMode); put("effortMode", c.effortMode)
    }

    private fun configFromJson(o: JSONObject?): EngineConfig {
        if (o == null) return defaultConfig()
        val def = defaultConfig()
        return EngineConfig(
            apiUrl = o.optString("apiUrl", def.apiUrl),
            apiKey = o.optString("apiKey", def.apiKey),
            model = o.optString("model", def.model),
            maxTokens = o.optInt("maxTokens", def.maxTokens),
            temperature = o.optDouble("temperature", def.temperature),
            systemPrompt = o.optString("systemPrompt", def.systemPrompt),
            topP = o.optDouble("topP", def.topP),
            maxContextTokens = o.optInt("maxContextTokens", def.maxContextTokens),
            maxToolIterations = o.optInt("maxToolIterations", def.maxToolIterations),
            demoMode = o.optBoolean("demoMode", false),
            effortMode = o.optString("effortMode", "turbo")
        )
    }

    private fun messageToJson(m: Message): JSONObject = JSONObject().apply {
        put("role", m.role)
        if (m.content != null) put("content", m.content)
        if (m.toolCallId != null) put("toolCallId", m.toolCallId)
        if (m.name != null) put("name", m.name)
        if (m.reasoningContent != null) put("reasoningContent", m.reasoningContent)
        if (!m.toolCalls.isNullOrEmpty()) {
            put("toolCalls", JSONArray().apply {
                m.toolCalls.forEach { tc ->
                    put(JSONObject().put("id", tc.id).put("name", tc.name).put("arguments", tc.arguments))
                }
            })
        }
    }

    private fun messageFromJson(o: JSONObject): Message {
        val tcArr = o.optJSONArray("toolCalls")
        val calls = if (tcArr != null && tcArr.length() > 0) {
            List(tcArr.length()) { i ->
                val c = tcArr.getJSONObject(i)
                ToolCall(c.optString("id"), c.optString("name"), c.optString("arguments", "{}"))
            }
        } else null
        return Message(
            role = o.optString("role", "user"),
            content = if (o.has("content") && !o.isNull("content")) o.optString("content") else null,
            toolCalls = calls,
            toolCallId = if (o.has("toolCallId") && !o.isNull("toolCallId")) o.optString("toolCallId") else null,
            name = if (o.has("name") && !o.isNull("name")) o.optString("name") else null,
            reasoningContent = if (o.has("reasoningContent") && !o.isNull("reasoningContent")) o.optString("reasoningContent") else null
        )
    }
}
