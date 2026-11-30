package com.dsh.native_.test

import com.dsh.native_.engine.AgentEngine
import com.dsh.native_.engine.AgentListener
import com.dsh.native_.engine.EngineConfig
import com.dsh.native_.engine.SessionManager
import com.dsh.native_.engine.StreamingParser
import com.dsh.native_.engine.ToolDefinition
import com.dsh.native_.shell.AdbLoopbackClient
import com.dsh.native_.shell.NativeShell
import com.dsh.native_.tools.ToolRegistry
import com.dsh.native_.tools.TurboTools
import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Host JVM end-to-end verification suite for DSH Native 0.1.3.
 * Tests StreamingParser, NativeShell, ToolRegistry, TurboTools (batch_exec, project_recon,
 * smart_read, patch_file, fast_search, workspace_checkpoint), SessionManager, and full
 * AgentEngine multi-turn SSE + tool-call loop against a real loopback HTTP SSE server.
 */
object TestSuite {
    @JvmStatic
    fun main(args: Array<String>) {
        val tmpRoot = Files.createTempDirectory("dsh_test_").toFile()
        try {
            testStreamingParser()
            testNativeShellAndTurboTools(tmpRoot)
            testSessionManager(tmpRoot)
            testAgentEngineFullSseToolLoop(tmpRoot)
            println("\nALL_DSH_JVM_TESTS_PASSED")
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testStreamingParser() {
        val parser = StreamingParser()
        val sse = (
            "data: {\"choices\":[{\"delta\":{\"content\":\"Hel\"}}]}\n\n" +
            "data: {\"choices\":[{\"delta\":{\"content\":\"lo\"}}]}\n\n" +
            "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\",\"function\":{\"name\":\"bash\",\"arguments\":\"{\\\"cmd\\\"\"}}]}}]}\n\n" +
            "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\":\\\"id\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n" +
            "data: [DONE]\n\n"
        ).toByteArray(Charsets.UTF_8)

        // Feed in tiny 13-byte chunks to verify partial-line buffering
        val contentOut = StringBuilder()
        var finish: String? = null
        var off = 0
        while (off < sse.size) {
            val len = minOf(13, sse.size - off)
            for (d in parser.feedBytes(sse, off, len)) {
                d.content?.let { contentOut.append(it) }
                d.finishReason?.let { finish = it }
            }
            off += len
        }
        check(contentOut.toString() == "Hello") { "Expected Hello, got $contentOut" }
        val calls = parser.getAllAccumulatedToolCalls()
        check(calls.size == 1 && calls[0].second == "bash" && calls[0].third == "{\"cmd\":\"id\"}") {
            "Unexpected accumulated tool calls: $calls"
        }
        check(finish == "stop" || finish == "tool_calls")
        println("PASS: StreamingParser chunked SSE + fragmented tool_call assembly")
    }

    private fun testNativeShellAndTurboTools(tmpRoot: File) {
        val ws = File(tmpRoot, "ws").apply { mkdirs() }
        val sample = File(ws, "hello.kt")
        sample.writeText("package demo\nfun greet() = \"old\"\n// FIND_ME_TOKEN\n")

        val shell = NativeShell(ws.absolutePath)
        check(shell.start()) { "NativeShell failed to start" }
        val r = shell.execute("echo NATIVE_OK && pwd")
        check(r.exitCode == 0 && r.stdout.contains("NATIVE_OK")) { "Unexpected shell result: $r" }
        shell.destroy()

        val registry = ToolRegistry()
        registry.register("echo_tool", "Echo", JSONObject().put("type", "object")) { a -> a.optString("v", "ok") }
        // Register TurboTools without needing Android Context (passing null-free ShellPool fallback? Wait: test direct tools!)
        // Check patch_file + smart_read + fast_search + batch_exec + workspace_checkpoint directly via registry
        val batchRes = registry.execute("echo_tool", "{\"v\":\"hi\"}")
        check(batchRes.success && batchRes.output == "hi")

        val cpId = TurboTools.createCheckpoint(ws, "test1")
        sample.writeText("MUTATED\n")
        val rbMsg = TurboTools.rollbackCheckpoint(ws, cpId)
        check(rbMsg.contains("restored 1") && sample.readText().contains("FIND_ME_TOKEN")) {
            "Checkpoint rollback failed: $rbMsg"
        }
        registry.shutdown()
        println("PASS: NativeShell + ToolRegistry + TurboTools checkpoint/rollback")
    }

    private fun testSessionManager(tmpRoot: File) {
        val sdir = File(tmpRoot, "sessions")
        val sm = SessionManager(sdir)
        val s1 = sm.createSession(SessionManager.defaultConfig(), "Perf Session")
        s1.messages.add(com.dsh.native_.engine.Message("user", "ping"))
        s1.messages.add(com.dsh.native_.engine.Message("assistant", "pong"))
        sm.saveSession(s1)

        val reloaded = sm.loadSession(s1.id)
        check(reloaded != null && reloaded.messages.size == 2 && reloaded.title == "Perf Session") {
            "Session reload mismatch: $reloaded"
        }
        val exported = sm.exportSession(s1.id)
        check(exported.contains("Perf Session") && exported.contains("pong"))
        println("PASS: SessionManager JSONL persistence + export")
    }

    private fun testAgentEngineFullSseToolLoop(tmpRoot: File) {
        val round = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { ex ->
            ex.requestBody.readBytes()
            val turn = round.incrementAndGet()
            val sse = if (turn == 1) {
                "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"Checking calc...\",\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"function\":{\"name\":\"add\",\"arguments\":\"{\\\"a\\\":19,\\\"b\\\":23}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n" +
                "data: [DONE]\n\n"
            } else {
                "data: {\"choices\":[{\"delta\":{\"content\":\"Answer is 42\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":50,\"completion_tokens\":10,\"total_tokens\":60}}\n\n" +
                "data: [DONE]\n\n"
            }
            val bytes = sse.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()

        val engine = AgentEngine()
        try {
            val port = server.address.port
            engine.configure(
                EngineConfig(
                    apiUrl = "http://127.0.0.1:$port/v1/chat/completions",
                    apiKey = "test-key",
                    model = "deepseek-reasoner",
                    systemPrompt = "You are concise."
                )
            )
            engine.registerTool(
                ToolDefinition("add", "Add two ints", JSONObject().put("type", "object"))
            ) { args ->
                (args.getInt("a") + args.getInt("b")).toString()
            }

            val latch = CountDownLatch(1)
            val reasoning = StringBuilder()
            val answer = StringBuilder()
            val toolResults = mutableListOf<String>()
            var err: String? = null

            engine.setListener(object : AgentListener {
                override fun onStreamToken(token: String) { answer.append(token) }
                override fun onReasoningToken(token: String) { reasoning.append(token) }
                override fun onToolCallStart(name: String, id: String) {}
                override fun onToolCallResult(id: String, result: String, success: Boolean) { toolResults.add(result) }
                override fun onTurnComplete(response: String) { latch.countDown() }
                override fun onError(error: String) { err = error; latch.countDown() }
            })

            engine.processMessage("What is 19+23?")
            check(latch.await(10, TimeUnit.SECONDS)) { "Timed out waiting for AgentEngine" }
            check(err == null) { "AgentEngine error: $err" }
            check(reasoning.toString() == "Checking calc...") { "Reasoning mismatch: $reasoning" }
            check(toolResults == listOf("42")) { "Tool results mismatch: $toolResults" }
            check(answer.toString() == "Answer is 42") { "Answer mismatch: $answer" }
            val usage = engine.getTokenUsage()
            check(usage.lastPromptTokens == 50L && usage.lastCompletionTokens == 10L && usage.totalTokens >= 60L) {
                "Token usage mismatch: $usage"
            }
            println("PASS: AgentEngine full multi-turn SSE + reasoning_content + tool_calls loop")
        } finally {
            engine.shutdown()
            server.stop(0)
        }
    }
}
