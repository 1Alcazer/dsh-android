package com.dsh.native_.plugin

import android.util.Log
import com.dsh.native_.shell.ShellPool
import com.dsh.native_.tools.ToolRegistry
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipInputStream

data class PluginTool(
    val name: String,
    val description: String,
    val parameters: JSONObject = JSONObject(),
    val scriptPath: String = ""
)

data class Plugin(
    val name: String,
    val version: String,
    val description: String,
    val author: String,
    val enabled: Boolean = true,
    val tools: List<PluginTool> = emptyList(),
    val systemPromptExtension: String = ""
)

/**
 * Manages DSH Native plugins loaded from [pluginsDir], registering custom shell-backed tools
 * with [ToolRegistry] and providing system prompt / SKILL.md extensions for enabled plugins.
 */
class PluginManager(
    private val pluginsDir: File,
    private val registry: ToolRegistry,
    private val shellPool: ShellPool
) {
    private val plugins = ConcurrentHashMap<String, Plugin>()
    private val pluginDirs = ConcurrentHashMap<String, File>()

    fun loadAll(): Int {
        if (!pluginsDir.exists() && !pluginsDir.mkdirs()) return 0
        val dirs = pluginsDir.listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") }
            ?.sortedBy { it.name }
            ?: return 0

        var count = 0
        for (dir in dirs) {
            if (loadPlugin(dir) != null) count++
        }
        return count
    }

    fun loadPlugin(dir: File): Plugin? {
        if (!dir.isDirectory) return null
        val manifestFile = File(dir, MANIFEST_FILE)
        val skillFile = File(dir, SKILL_FILE)
        if (!manifestFile.isFile && !skillFile.isFile) return null

        return try {
            val manifest = if (manifestFile.isFile) JSONObject(manifestFile.readText()) else JSONObject()
            val name = manifest.optString("name").ifBlank { dir.name }
            val version = manifest.optString("version", "1.0.0")
            val description = manifest.optString("description", if (skillFile.isFile) "Skill plugin ($name)" else "")
            val author = manifest.optString("author", "")
            val disabledMarker = File(dir, DISABLED_MARKER)
            val enabled = !disabledMarker.exists() && manifest.optBoolean("enabled", true)

            val promptExt = buildString {
                val base = manifest.optString("systemPromptExtension", "").trim()
                if (base.isNotEmpty()) append(base)
                if (skillFile.isFile) {
                    if (isNotEmpty()) append("\n\n")
                    append(skillFile.readText(Charsets.UTF_8).trim())
                }
            }

            File(dir, SCRIPTS_DIR).listFiles()?.filter { it.isFile && it.extension == "sh" }
                ?.forEach { it.setExecutable(true) }
            val tools = loadPluginTools(dir, manifest.optJSONArray("tools"))

            val plugin = Plugin(
                name = name,
                version = version,
                description = description,
                author = author,
                enabled = enabled,
                tools = tools,
                systemPromptExtension = promptExt
            )

            plugins[name]?.let { existing ->
                if (existing.enabled) unregisterTools(existing)
            }
            plugins[name] = plugin
            pluginDirs[name] = dir
            if (plugin.enabled) registerTools(plugin)
            plugin
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load plugin from ${dir.absolutePath}", e)
            null
        }
    }

    fun enablePlugin(name: String): Boolean {
        val plugin = plugins[name] ?: return false
        if (plugin.enabled) return true

        pluginDirs[name]?.let { File(it, DISABLED_MARKER).delete() }
        val updated = plugin.copy(enabled = true)
        plugins[name] = updated
        registerTools(updated)
        return true
    }

    fun disablePlugin(name: String): Boolean {
        val plugin = plugins[name] ?: return false
        if (!plugin.enabled) return true

        unregisterTools(plugin)
        pluginDirs[name]?.let { runCatching { File(it, DISABLED_MARKER).createNewFile() } }
        plugins[name] = plugin.copy(enabled = false)
        return true
    }

    fun listPlugins(): List<Plugin> = plugins.values.sortedBy { it.name }

    fun getSystemPromptExtensions(): String =
        plugins.values
            .filter { it.enabled && it.systemPromptExtension.isNotBlank() }
            .sortedBy { it.name }
            .joinToString("\n\n") { "## Plugin: ${it.name}\n${it.systemPromptExtension.trim()}" }

    fun installFromZip(zipPath: String): Boolean {
        val zipFile = File(zipPath)
        if (!zipFile.isFile) return false
        if (!pluginsDir.exists() && !pluginsDir.mkdirs()) return false

        val stagingDir = File(pluginsDir, ".staging_${System.currentTimeMillis()}")
        return try {
            if (!stagingDir.mkdirs()) return false
            extractZipSafely(zipFile, stagingDir)

            val pluginRoot = resolvePluginRoot(stagingDir) ?: return false
            val manifestFile = File(pluginRoot, MANIFEST_FILE)
            val manifest = if (manifestFile.isFile) JSONObject(manifestFile.readText()) else JSONObject()
            val rawName = manifest.optString("name").ifBlank { pluginRoot.name }
            val safeDirName = rawName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            if (safeDirName.isBlank()) return false

            val targetDir = File(pluginsDir, safeDirName)
            if (plugins.containsKey(rawName)) {
                uninstallPlugin(rawName)
            } else if (targetDir.exists()) {
                targetDir.deleteRecursively()
            }

            if (!pluginRoot.renameTo(targetDir)) {
                pluginRoot.copyRecursively(targetDir, overwrite = true)
            }
            loadPlugin(targetDir) != null
        } catch (e: Exception) {
            Log.e(TAG, "Failed to install plugin from $zipPath", e)
            false
        } finally {
            stagingDir.deleteRecursively()
        }
    }

    fun uninstallPlugin(name: String): Boolean {
        val plugin = plugins.remove(name)
        val dir = pluginDirs.remove(name)
        if (plugin == null && dir == null) return false

        if (plugin?.enabled == true) {
            unregisterTools(plugin)
        }
        return dir?.deleteRecursively() ?: true
    }

    private fun loadPluginTools(pluginDir: File, manifestTools: JSONArray?): List<PluginTool> {
        val byName = LinkedHashMap<String, PluginTool>()

        if (manifestTools != null) {
            val toolsDir = File(pluginDir, TOOLS_DIR)
            val toolsCanonical = toolsDir.canonicalPath
            for (i in 0 until manifestTools.length()) {
                val item = manifestTools.opt(i) ?: continue
                when (item) {
                    is JSONObject -> parseToolJson(pluginDir, item)?.let { byName[it.name] = it }
                    is String -> {
                        val toolFile = File(toolsDir, if (item.endsWith(".json")) item else "$item.json")
                        if (toolFile.isFile && toolFile.canonicalPath.startsWith("$toolsCanonical${File.separator}")) {
                            runCatching { parseToolJson(pluginDir, JSONObject(toolFile.readText())) }
                                .getOrNull()?.let { byName[it.name] = it }
                        }
                    }
                }
            }
        }

        File(pluginDir, TOOLS_DIR).listFiles()
            ?.filter { it.isFile && it.extension == "json" }
            ?.sortedBy { it.name }
            ?.forEach { file ->
                runCatching { parseToolJson(pluginDir, JSONObject(file.readText())) }
                    .getOrNull()
                    ?.let { byName.putIfAbsent(it.name, it) }
            }

        return byName.values.toList()
    }

    private fun parseToolJson(pluginDir: File, json: JSONObject): PluginTool? {
        val name = json.optString("name").trim()
        if (name.isEmpty()) return null
        val description = json.optString("description", "")
        val parameters = json.optJSONObject("parameters") ?: JSONObject()
        val rawScript = json.optString("scriptPath").ifBlank { json.optString("script") }
        val scriptPath = resolveScriptPath(pluginDir, name, rawScript)
        return PluginTool(name, description, parameters, scriptPath)
    }

    private fun resolveScriptPath(pluginDir: File, toolName: String, rawScript: String): String {
        val baseCanonical = pluginDir.canonicalPath
        val candidates = buildList {
            if (rawScript.isNotBlank()) {
                add(File(pluginDir, rawScript))
                add(File(File(pluginDir, SCRIPTS_DIR), rawScript))
            }
            add(File(File(pluginDir, SCRIPTS_DIR), "$toolName.sh"))
        }
        val resolved = candidates.firstOrNull { file ->
            file.isFile && file.canonicalPath.startsWith("$baseCanonical${File.separator}")
        } ?: return ""

        resolved.setExecutable(true)
        return resolved.canonicalPath
    }

    private fun registerTools(plugin: Plugin) {
        plugin.tools.forEach { pluginTool ->
            val schema = if (pluginTool.parameters.length() > 0) pluginTool.parameters
            else JSONObject().put("type", "object").put("properties", JSONObject())
            registry.register(pluginTool.name, pluginTool.description, schema) { args ->
                if (pluginTool.scriptPath.isBlank()) {
                    "Error: no script configured for plugin tool '${pluginTool.name}'"
                } else {
                    val scriptFile = File(pluginTool.scriptPath)
                    if (!scriptFile.isFile) {
                        "Error: script not found at '${pluginTool.scriptPath}'"
                    } else {
                        val escapedScript = shellEscape(pluginTool.scriptPath)
                        val escapedArgs = shellEscape(args.toString())
                        val command = "DSH_TOOL_NAME=${shellEscape(pluginTool.name)} DSH_TOOL_ARGS=$escapedArgs sh $escapedScript $escapedArgs"
                        val res = shellPool.execute(command)
                        buildString {
                            if (res.stdout.isNotEmpty()) append(res.stdout.trimEnd())
                            if (res.stderr.isNotEmpty()) {
                                if (isNotEmpty()) append('\n')
                                append("stderr: ").append(res.stderr.trimEnd())
                            }
                            if (res.exitCode != 0) append("\nexit_code: ").append(res.exitCode)
                        }.ifEmpty { "ok (exit 0)" }
                    }
                }
            }
        }
    }

    private fun unregisterTools(plugin: Plugin) {
        plugin.tools.forEach { pluginTool ->
            registry.unregister(pluginTool.name)
        }
    }

    private fun extractZipSafely(zipFile: File, destDir: File) {
        val destCanonical = destDir.canonicalPath
        ZipInputStream(FileInputStream(zipFile)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val outFile = File(destDir, entry.name)
                val outCanonical = outFile.canonicalPath
                val isChild = outCanonical.startsWith("$destCanonical${File.separator}")
                if (!isChild && !(entry.isDirectory && outCanonical == destCanonical)) {
                    throw SecurityException("Blocked zip path traversal entry: ${entry.name}")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    outFile.outputStream().use { out -> zis.copyTo(out) }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    private fun resolvePluginRoot(stagingDir: File): File? {
        if (File(stagingDir, MANIFEST_FILE).isFile || File(stagingDir, SKILL_FILE).isFile) return stagingDir
        return stagingDir.listFiles()
            ?.singleOrNull { it.isDirectory && (File(it, MANIFEST_FILE).isFile || File(it, SKILL_FILE).isFile) }
    }

    private fun shellEscape(value: String): String = "'${value.replace("'", "'\"'\"'")}'"

    companion object {
        private const val TAG = "PluginManager"
        private const val MANIFEST_FILE = "plugin.json"
        private const val SKILL_FILE = "SKILL.md"
        private const val TOOLS_DIR = "tools"
        private const val SCRIPTS_DIR = "scripts"
        private const val DISABLED_MARKER = ".disabled"
    }
}
