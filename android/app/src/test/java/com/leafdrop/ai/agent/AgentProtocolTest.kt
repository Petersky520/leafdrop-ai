package com.leafdrop.ai.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import kotlin.concurrent.thread
import kotlin.time.TimeSource

class AgentProtocolTest {
    private val key = "test-only-secret-key"
    private val config = AgentConfig(apiKey = key)
    private val tools = AGENT_TOOL_SPECS.take(1)

    @Test fun endpointAllowsOnlyExplicitLoopbackHttp() {
        assertEquals("example.com", validateEndpointUrl("https://example.com/v1", false).host)
        for (host in listOf("localhost", "127.0.0.1", "10.0.2.2", "LOCALHOST")) {
            assertEquals(host, validateEndpointUrl("http://$host:11434/v1", true).host)
            assertThrows(IllegalArgumentException::class.java) { validateEndpointUrl("http://$host/v1", false) }
        }
        for (url in listOf("", "https://bad host", "https:/missing-host", "http://example.com", "http://localhost.example.com",
            "http://127.0.0.2", "http://[::1]", "https://user:pass@host", "file:///tmp/keys", "ftp://example.com",
            "https://example.com?key=credential", "https://example.com/#fragment")) {
            assertThrows(url, IllegalArgumentException::class.java) { validateEndpointUrl(url, true) }
        }
    }

    @Test fun redactRemovesRawHeaderQueryAndEncodedKeys() {
        val message = "Error $key\n" + "at fake.stack.Frame\n".repeat(100) +
            "Bearer anotherSecret, x-Goog-Api-Key: headerSecret\n$key" +
            "\nhttps://example.com/?key=querySecret"
        val redacted = redactSecret(message, key)
        for (secret in listOf(key, "anotherSecret", "headerSecret", "querySecret")) assertFalse(redacted.contains(secret))
        assertFalse(redactSecret("https://example.com/my%2Fkey", "my/key").contains("my%2Fkey"))
        assertTrue(redacted.contains("at fake.stack.Frame"))
    }

    @Test fun openAiRequestAndToolRoundTrip() = runBlocking {
        val transport = RecordingTransport(
            """{"choices":[{"message":{"content":[{"type":"text","text":"分析"},{"type":"text","text":"中"}],"tool_calls":[{"id":"known","function":{"name":"get_workspace_overview","arguments":"{}"}},{"id":null,"function":{"name":"query_formulation_data","arguments":{"limit":3}}}]}}]}""",
            """{"choices":[{"message":{"content":"完成"}}]}""",
        )
        val client = LlmClient(transport)
        val user = WireTurn.UserText("分析数据")
        val reply = client.complete(config, "角色说明", listOf(user), tools)
        assertEquals("分析中", reply.text)
        assertEquals(listOf("known", "call_1"), reply.toolCalls.map { it.id })
        assertEquals(3, JSONObject(reply.toolCalls[1].argumentsJson).optInt("limit"))
        val followUp = listOf(user, reply) + reply.toolCalls.map { WireTurn.ToolResultTurn(it.id, it.name, """{"status":"ok"}""") }
        assertEquals("完成", client.complete(config.copy(baseUrl = "https://api.deepseek.com/v1/chat/completions/"),
            "角色说明", followUp, emptyList()).text)
        val (first, second) = transport.requests
        assertEquals("https://api.deepseek.com/v1/chat/completions", first.url)
        assertEquals(first.url, second.url)
        assertEquals(mapOf("Authorization" to "Bearer $key"), first.headers)
        assertFalse(first.bodyJson.contains(key))
        val body = JSONObject(first.bodyJson)
        assertEquals("deepseek-chat", body.optString("model"))
        assertEquals("auto", body.optString("tool_choice"))
        assertEquals("get_workspace_overview", body.reqArr("tools").reqObj(0).reqObj("function").optString("name"))
        assertEquals("system", body.reqArr("messages").reqObj(0).optString("role"))
        val history = JSONObject(second.bodyJson).reqArr("messages")
        assertEquals("assistant", history.reqObj(2).optString("role"))
        assertEquals("call_1", history.reqObj(4).optString("tool_call_id"))
        assertEquals("""{"status":"ok"}""", history.reqObj(4).optString("content"))
    }

    @Test fun geminiUsesHeaderEncodesModelAndPreservesThoughtSignature() = runBlocking {
        val transport = RecordingTransport(
            """{"candidates":[{"content":{"parts":[{"text":"内部想法","thought":true},{"text":"准备"},{"functionCall":{"name":"get_workspace_overview","args":{}},"thoughtSignature":"signed+/="},{"functionCall":{"name":"query_formulation_data","args":{"limit":3}}}]}}]}""",
            """{"candidates":[{"content":{"parts":[{"text":"完成"}]}}]}""",
        )
        val gemini = config.copy(presetId = "gemini", protocol = ApiProtocol.GEMINI_NATIVE,
            baseUrl = "https://generativelanguage.googleapis.com/v1beta/", model = "models/example /模型")
        val llm = LlmClient(transport)
        val user = WireTurn.UserText("分析 $key")
        val reply = llm.complete(gemini, "系统", listOf(user), AGENT_TOOL_SPECS)
        assertEquals("准备", reply.text)
        assertEquals("signed+/=", reply.toolCalls.first().thoughtSignature)
        assertEquals(3, JSONObject(reply.toolCalls.last().argumentsJson).optInt("limit"))
        val next = listOf(user, reply) + reply.toolCalls.map { WireTurn.ToolResultTurn(it.id, it.name, """{"count":3}""") }
        assertEquals("完成", llm.complete(gemini, "系统", next, tools).text)
        for (request in transport.requests) {
            assertEquals("https://generativelanguage.googleapis.com/v1beta/models/example%20%2F%E6%A8%A1%E5%9E%8B:generateContent", request.url)
            assertEquals(mapOf("x-goog-api-key" to key), request.headers)
            assertFalse(request.bodyJson.contains(key))
        }
        val first = JSONObject(transport.requests.first().bodyJson)
        assertEquals("系统", first.reqObj("systemInstruction").reqArr("parts").reqObj(0).optString("text"))
        assertEquals(21, first.reqArr("tools").reqObj(0).reqArr("functionDeclarations").length())
        val turns = JSONObject(transport.requests.last().bodyJson).reqArr("contents")
        assertEquals(listOf("user", "model", "user"), turns.objects().map { it.optString("role") })
        assertEquals("signed+/=", turns.reqObj(1).reqArr("parts").reqObj(1).optString("thoughtSignature"))
        val results = turns.reqObj(2).reqArr("parts")
        assertEquals(2, results.length())
        val response = results.reqObj(0).reqObj("functionResponse")
        assertEquals("get_workspace_overview", response.optString("name"))
        assertEquals(3, response.reqObj("response").reqObj("result").optInt("count"))
    }

    @Test fun geminiRequiresKeyAndExplainsPromptBlocking() = runBlocking {
        val transport = RecordingTransport("""{"promptFeedback":{"blockReason":"SAFETY"}}""")
        val llm = LlmClient(transport)
        val gemini = config.copy(protocol = ApiProtocol.GEMINI_NATIVE)
        assertTrue(llm.testConnection(gemini.copy(apiKey = "")).contains("填写 API Key"))
        assertTrue(transport.requests.isEmpty())
        assertTrue(llm.testConnection(gemini).contains("SAFETY"))
        assertEquals(1, transport.requests.size)
    }

    @Test fun connectionSeparatesHttpAndTransportFailuresWithoutSecrets() = runBlocking {
        for ((status, hint) in mapOf(401 to "API Key", 403 to "无权", 404 to "不存在", 429 to "限流", 503 to "服务端")) {
            val result = LlmClient(object : LlmTransport {
                override suspend fun postJson(request: HttpExchangeRequest) =
                    HttpExchangeResponse(status, "$key Bearer hidden-token x-goog-api-key: private-header")
            }).testConnection(config)
            assertTrue(result, result.contains("HTTP $status") && result.contains(hint))
            for (secret in listOf(key, "hidden-token", "private-header")) assertFalse(result.contains(secret))
        }
        for ((error, hint) in listOf(SocketTimeoutException(key) to "超时", SSLHandshakeException(key) to "TLS",
            java.net.UnknownHostException(key) to "网络不可达")) {
            val result = LlmClient(object : LlmTransport {
                override suspend fun postJson(request: HttpExchangeRequest): HttpExchangeResponse = throw error
            }).testConnection(config)
            assertTrue(result.contains(hint))
            assertFalse(result.contains(key))
        }
        val success = LlmClient(RecordingTransport("""{"choices":[{"message":{"content":"OK"}}]}""")).testConnection(config)
        assertTrue(success.matches(Regex("连接成功 · deepseek-chat · [0-9]+ ms")))
    }

    @Test fun validateConfigAllowsShortLocalTestKeySubstringButRejectsRealSecretLeak() {
        val local = AgentConfig(presetId = "ollama", baseUrl = "http://127.0.0.1:11434/v1", apiKey = "mock",
            model = "mock-leafdrop", allowLocalHttp = true)
        assertEquals("127.0.0.1", validateConfig(local).host)
        assertThrows(IllegalArgumentException::class.java) {
            validateConfig(local.copy(model = "mock"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            validateConfig(local.copy(apiKey = "dummy-test-value", model = "prefix-dummy-test-value"))
        }
    }

    @Test fun cancellingTransportPromptlyAbortsSlowSocket() = runBlocking {
        val requestStarted = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val acceptThread = thread(isDaemon = true) {
            try {
                server.accept().use { client ->
                    val reader = client.getInputStream().bufferedReader(Charsets.UTF_8)
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    requestStarted.countDown()
                    releaseServer.await(10, TimeUnit.SECONDS)
                }
            } catch (_: Exception) {
            }
        }
        try {
            val transport = HttpUrlConnectionTransport(connectTimeoutMs = 5_000, readTimeoutMs = 15_000)
            var cancelled = false
            val started = TimeSource.Monotonic.markNow()
            val job = launch(Dispatchers.IO) {
                try {
                    transport.postJson(HttpExchangeRequest(
                        "http://127.0.0.1:${server.localPort}/v1/chat/completions",
                        emptyMap(),
                        """{"model":"mock","messages":[{"role":"user","content":"hi"}]}""",
                    ))
                } catch (_: CancellationException) {
                    cancelled = true
                }
            }
            withTimeout(3_000) {
                while (requestStarted.count > 0) delay(20)
            }
            delay(150)
            job.cancel()
            job.join()
            assertTrue("Expected CancellationException on socket abort", cancelled)
            assertTrue("Cancel took ${started.elapsedNow().inWholeMilliseconds} ms", started.elapsedNow().inWholeMilliseconds < 2_500)
        } finally {
            releaseServer.countDown()
            runCatching { server.close() }
            acceptThread.join(1_000)
        }
    }
}

internal fun JSONObject.reqObj(key: String): JSONObject =
    requireNotNull(optJSONObject(key)) { "Missing JSON object field: $key" }

internal fun JSONObject.reqArr(key: String): JSONArray =
    requireNotNull(optJSONArray(key)) { "Missing JSON array field: $key" }

internal fun JSONArray.reqObj(index: Int): JSONObject =
    requireNotNull(optJSONObject(index)) { "Missing JSON object element at index $index" }

internal class RecordingTransport(vararg bodies: String) : LlmTransport {
    private val responses = ArrayDeque(bodies.asList())
    val requests = mutableListOf<HttpExchangeRequest>()

    override suspend fun postJson(request: HttpExchangeRequest): HttpExchangeResponse {
        requests += request
        return HttpExchangeResponse(200, responses.removeFirst())
    }
}
