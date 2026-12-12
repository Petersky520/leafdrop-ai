package com.leafdrop.ai.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLEncoder
import javax.net.ssl.SSLException
import kotlin.time.TimeSource

private val localHosts = setOf("localhost", "127.0.0.1", "10.0.2.2")
private val secretHeader = Regex("""(?i)(?:\bBearer[ \t]+|\bx-goog-api-key["']?\s*:\s*["']?)[^\s"'<>;,\\]+""")
private val secretQuery = Regex("""(?i)([?&](?:key|api[_-]?key|access_token)=)[^&#\s"'<>\\]+""")

fun validateEndpointUrl(baseUrl: String, allowLocalHttp: Boolean): URI {
    val value = baseUrl.trim()
    require(value.isNotEmpty()) { "请填写 Base URL。" }
    val uri = try {
        URI(value)
    } catch (_: java.net.URISyntaxException) {
        throw IllegalArgumentException("Base URL 格式无效。")
    }
    require(uri.rawUserInfo == null) { "Base URL 不得包含用户名或密码。" }
    val scheme = uri.scheme?.lowercase()
    require(scheme == "https" || scheme == "http") { "Base URL 须使用 HTTPS 或 HTTP。" }
    val host = requireNotNull(uri.host) { "Base URL 缺少有效主机名。" }
    require(uri.port == -1 || uri.port in 1..65535) { "Base URL 端口无效。" }
    require(uri.rawQuery == null && uri.rawFragment == null) { "Base URL 不得含查询参数或片段。" }
    require(scheme == "https" || (allowLocalHttp && host.lowercase() in localHosts)) {
        "请使用 HTTPS。开启本机 HTTP 后仅允许 localhost、127.0.0.1 或 10.0.2.2。"
    }
    return uri
}

fun redactSecret(text: String, apiKey: String): String {
    var safe = secretHeader.replace(text) { "***" }
    safe = secretQuery.replace(safe) { it.groupValues[1] + "***" }
    for (key in listOf(apiKey, apiKey.trim()).distinct().filter { it.length >= 4 }) {
        safe = safe.replace(key, "***")
        safe = safe.replace(JSONObject.quote(key).removeSurrounding("\""), "***")
        val encoded = encodePath(key)
        if (encoded != key) safe = safe.replace(encoded, "***")
    }
    return safe
}

internal fun String.redacted(apiKey: String): String =
    if (apiKey.trim().length in 1..3) redactSecret(replace(apiKey.trim(), "***"), "")
    else redactSecret(this, apiKey)

fun JSONObject.optNonBlank(key: String): String? =
    if (!has(key) || isNull(key)) null else optString(key).trim().takeIf { it.isNotEmpty() }

internal fun json(vararg fields: Pair<String, Any?>): JSONObject = JSONObject().apply {
    fields.forEach { (key, value) -> put(key, jsonValue(value)) }
}

private fun jsonValue(value: Any?): Any = when (value) {
    null -> JSONObject.NULL
    is JSONObject, is JSONArray -> value
    is Map<*, *> -> JSONObject().apply {
        value.forEach { (key, element) -> put(key.toString(), jsonValue(element)) }
    }
    is Iterable<*> -> JSONArray().apply { value.forEach { put(jsonValue(it)) } }
    else -> value
}

internal fun jsonObject(text: String): JSONObject {
    val tokener = JSONTokener(text)
    return (tokener.nextValue() as? JSONObject)?.also {
        require(tokener.nextClean() == '\u0000') { "JSON 对象后包含多余内容。" }
    } ?: throw IllegalArgumentException("需要 JSON 对象。")
}

internal fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull(::optJSONObject)

data class HttpExchangeRequest(val url: String, val headers: Map<String, String>, val bodyJson: String) {
    override fun toString(): String = "HttpExchangeRequest"
}

data class HttpExchangeResponse(val statusCode: Int, val body: String) {
    override fun toString(): String = "HttpExchangeResponse(statusCode=$statusCode)"
}

interface LlmTransport {
    suspend fun postJson(request: HttpExchangeRequest): HttpExchangeResponse
}

class HttpUrlConnectionTransport(
    private val connectTimeoutMs: Int = 20_000,
    private val readTimeoutMs: Int = 60_000,
) : LlmTransport {
    override suspend fun postJson(request: HttpExchangeRequest): HttpExchangeResponse = coroutineScope {
        val scopeContext = coroutineContext
        val key = request.headers["x-goog-api-key"] ?: request.headers["Authorization"]?.removePrefix("Bearer ").orEmpty()
        val connection = try {
            withContext(Dispatchers.IO) {
                URI(request.url).toURL().openConnection() as HttpURLConnection
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw IOException(networkError(error).redacted(key))
        }
        val watcher = launch(Dispatchers.IO) {
            try {
                awaitCancellation()
            } finally {
                runCatching { connection.disconnect() }
            }
        }
        try {
            runInterruptible(Dispatchers.IO) {
                if (!scopeContext.isActive) throw CancellationException("请求已取消")
                try {
                    connection.requestMethod = "POST"
                    connection.instanceFollowRedirects = false
                    connection.connectTimeout = connectTimeoutMs
                    connection.readTimeout = readTimeoutMs
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    connection.setRequestProperty("Accept", "application/json")
                    request.headers.forEach(connection::setRequestProperty)
                    val payload = request.bodyJson.toByteArray(Charsets.UTF_8)
                    connection.setFixedLengthStreamingMode(payload.size)
                    connection.outputStream.use { it.write(payload) }
                    val status = connection.responseCode
                    val ok = status in 200..299
                    val stream = if (ok) connection.inputStream else connection.errorStream
                    val body = stream?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                        val buffer = CharArray(4096)
                        val limit = if (ok) 2_000_000 else 2048 + key.length
                        buildString {
                            while (length < limit) {
                                if (Thread.currentThread().isInterrupted || !scopeContext.isActive) {
                                    throw InterruptedException()
                                }
                                val count = reader.read(buffer, 0, minOf(buffer.size, limit - length))
                                if (count < 0) break
                                append(buffer, 0, count)
                            }
                            if (ok && length == limit) throw IOException("服务端响应过大。")
                        }
                    }.orEmpty()
                    HttpExchangeResponse(status, if (ok) body else body.redacted(key).take(2048))
                } catch (error: InterruptedException) {
                    throw error
                } catch (error: Exception) {
                    if (!scopeContext.isActive) throw CancellationException("请求已取消", error)
                    throw IOException(networkError(error).redacted(key))
                }
            }
        } finally {
            watcher.cancel()
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { connection.disconnect() }
            }
        }
    }
}

sealed interface WireTurn {
    data class UserText(val text: String) : WireTurn
    data class AssistantTurn(val text: String?, val toolCalls: List<WireToolCall>) : WireTurn
    data class ToolResultTurn(val toolCallId: String, val toolName: String, val resultJson: String) : WireTurn
}

data class WireToolCall(val id: String, val name: String, val argumentsJson: String, val thoughtSignature: String? = null)
data class ToolSpec(val name: String, val description: String, val parametersSchemaJson: JSONObject)

private fun encodePath(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

internal fun validateConfig(config: AgentConfig, requireKey: Boolean = true): URI {
    val endpoint = validateEndpointUrl(config.baseUrl, config.allowLocalHttp)
    require(config.model.isNotBlank()) { "请填写模型名。" }
    require(config.temperature in 0.0..2.0) { "温度须在 0 到 2 之间。" }
    require(config.maxToolSteps > 0) { "工具步数上限须为正整数。" }
    require(!config.requiresApiKey || !requireKey || config.apiKey.isNotBlank()) { "请填写 API Key。" }
    require(config.apiKey.trim().all { it.code in 33..126 }) { "API Key 含无效字符。" }
    val metadata = listOf(config.baseUrl, endpoint.path.orEmpty(), config.model, config.presetId)
    val key = config.apiKey.trim()
    require(metadata.none { field ->
        redactSecret(field, "") != field ||
            (key.isNotEmpty() && (field.trim() == key || (key.length >= 8 && redactSecret(field, key) != field)))
    }) {
        "请仅在 API Key 输入框填写密钥。"
    }
    return endpoint
}

class LlmClient(private val transport: LlmTransport = HttpUrlConnectionTransport()) {
    suspend fun complete(
        config: AgentConfig,
        systemPrompt: String,
        turns: List<WireTurn>,
        tools: List<ToolSpec>,
    ): WireTurn.AssistantTurn {
        val endpoint = validateConfig(config).toASCIIString().trimEnd('/')
        val key = config.apiKey.trim()
        val gemini = config.protocol == ApiProtocol.GEMINI_NATIVE
        val safePrompt = systemPrompt.redacted(key)
        val safeTurns = turns.map { turn ->
            when (turn) {
                is WireTurn.UserText -> turn.copy(text = turn.text.redacted(key))
                is WireTurn.AssistantTurn -> turn.safe(key)
                is WireTurn.ToolResultTurn -> turn.copy(
                    toolCallId = turn.toolCallId.redacted(key), toolName = turn.toolName.redacted(key),
                    resultJson = redactJsonStrings(turn.resultJson, key),
                )
            }
        }
        val request = if (gemini) {
            val model = config.model.trim().removePrefix("models/")
            require(model.isNotBlank()) { "请填写有效的 Gemini 模型名。" }
            HttpExchangeRequest(
                "$endpoint/models/${encodePath(model)}:generateContent",
                mapOf("x-goog-api-key" to key), geminiBody(config, safePrompt, safeTurns, tools).toString(),
            )
        } else {
            val url = if (endpoint.endsWith("/chat/completions")) endpoint else "$endpoint/chat/completions"
            val headers = if (key.isEmpty()) emptyMap() else mapOf("Authorization" to "Bearer $key")
            HttpExchangeRequest(url, headers, openAiBody(config, safePrompt, safeTurns, tools).toString())
        }
        val response = try {
            transport.postJson(request)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw IOException(networkError(error).redacted(key))
        }
        if (response.statusCode !in 200..299) {
            val detail = response.body.redacted(key).take(2048).trim()
            throw IOException(listOf(httpError(response.statusCode), detail).filter(String::isNotEmpty).joinToString(" ").redacted(key))
        }
        val body = try {
            jsonObject(response.body)
        } catch (_: Exception) {
            throw IOException("服务返回了无效 JSON。")
        }
        val reply = if (gemini) parseGemini(body, key) else parseOpenAi(body)
        if (reply.text.isNullOrBlank() && reply.toolCalls.isEmpty()) throw IOException("模型未返回文字或工具调用。")
        return reply.safe(key)
    }

    suspend fun testConnection(config: AgentConfig): String {
        val start = TimeSource.Monotonic.markNow()
        return try {
            complete(config, "这是连接测试，请仅回复 OK。", listOf(WireTurn.UserText("OK?")), emptyList())
            "连接成功 · ${config.model.trim()} · ${start.elapsedNow().inWholeMilliseconds} ms".redacted(config.apiKey)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            "连接失败 · ${error.message ?: "请检查配置和网络。"}".redacted(config.apiKey)
        }
    }
}

private fun WireTurn.AssistantTurn.safe(key: String): WireTurn.AssistantTurn = copy(
    text = text?.redacted(key),
    toolCalls = toolCalls.map {
        // Gemini signatures are opaque. Replay them byte-for-byte, or reject an unsafe response.
        require(it.thoughtSignature == it.thoughtSignature?.let { signature -> redactSecret(signature, key) }) {
            "模型工具签名含敏感内容。"
        }
        it.copy(id = it.id.redacted(key), name = it.name.redacted(key),
            argumentsJson = redactJsonStrings(it.argumentsJson, key))
    },
)

private fun ToolSpec.declaration() = json("name" to name, "description" to description, "parameters" to parametersSchemaJson)

private fun openAiBody(
    config: AgentConfig, systemPrompt: String, turns: List<WireTurn>, tools: List<ToolSpec>,
): JSONObject {
    val messages = listOf(json("role" to "system", "content" to systemPrompt)) + turns.map { turn ->
        when (turn) {
            is WireTurn.UserText -> json("role" to "user", "content" to turn.text)
            is WireTurn.AssistantTurn -> json("role" to "assistant", "content" to turn.text).apply {
                if (turn.toolCalls.isNotEmpty()) put("tool_calls", jsonValue(turn.toolCalls.map {
                    json("id" to it.id, "type" to "function", "function" to json("name" to it.name, "arguments" to it.argumentsJson))
                }))
            }
            is WireTurn.ToolResultTurn -> json("role" to "tool", "tool_call_id" to turn.toolCallId, "content" to turn.resultJson)
        }
    }
    return json("model" to config.model.trim(), "temperature" to config.temperature, "messages" to messages).apply {
        if (tools.isNotEmpty()) {
            put("tools", jsonValue(tools.map { json("type" to "function", "function" to it.declaration()) }))
            put("tool_choice", "auto")
        }
    }
}

private fun geminiBody(
    config: AgentConfig, systemPrompt: String, turns: List<WireTurn>, tools: List<ToolSpec>,
): JSONObject {
    val contents = JSONArray()
    var previousRole: String? = null
    var parts = JSONArray()
    fun add(role: String, newParts: List<JSONObject>) {
        if (role != previousRole) {
            parts = JSONArray()
            contents.put(json("role" to role, "parts" to parts))
            previousRole = role
        }
        newParts.forEach { parts.put(it) }
    }
    for (turn in turns) when (turn) {
        is WireTurn.UserText -> add("user", listOf(json("text" to turn.text)))
        is WireTurn.AssistantTurn -> add("model", buildList {
            turn.text?.let { add(json("text" to it)) }
            turn.toolCalls.forEach {
                val args = runCatching { jsonObject(it.argumentsJson) }.getOrElse { JSONObject() }
                add(json("functionCall" to json("name" to it.name, "args" to args)).apply {
                    it.thoughtSignature?.let { signature -> put("thoughtSignature", signature) }
                })
            }
        })
        is WireTurn.ToolResultTurn -> add("user", listOf(json("functionResponse" to json(
            "name" to turn.toolName, "response" to json("result" to jsonObject(turn.resultJson)),
        ))))
    }
    return json(
        "systemInstruction" to json("parts" to listOf(json("text" to systemPrompt))),
        "contents" to contents, "generationConfig" to json("temperature" to config.temperature),
    ).apply {
        if (tools.isNotEmpty()) put("tools", jsonValue(listOf(json("functionDeclarations" to tools.map { it.declaration() }))))
    }
}

private fun parseOpenAi(body: JSONObject): WireTurn.AssistantTurn {
    val message = body.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
        ?: throw IOException("OpenAI 兼容响应缺少消息。")
    val chunks = message.optJSONArray("content")
    val text = if (chunks == null) message.optNonBlank("content") else chunks.objects()
        .filter { it.optString("type") == "text" && !it.isNull("text") }
        .joinToString("") { it.optString("text") }.takeIf(String::isNotBlank)
    val calls = message.optJSONArray("tool_calls")?.objects().orEmpty().mapIndexedNotNull { index, call ->
        val function = call.optJSONObject("function") ?: return@mapIndexedNotNull null
        val name = function.optNonBlank("name") ?: return@mapIndexedNotNull null
        val args = function.optJSONObject("arguments")?.toString() ?: function.optNonBlank("arguments") ?: "{}"
        WireToolCall(call.optNonBlank("id") ?: "call_$index", name, args)
    }
    return WireTurn.AssistantTurn(text, calls)
}

private fun parseGemini(body: JSONObject, key: String): WireTurn.AssistantTurn {
    body.optJSONObject("promptFeedback")?.optNonBlank("blockReason")?.let {
        throw IOException("Gemini 拒绝处理该请求（${it.redacted(key)}）。")
    }
    val candidate = body.optJSONArray("candidates")?.optJSONObject(0)
        ?: throw IOException("Gemini 响应缺少候选结果。")
    val parts = candidate.optJSONObject("content")?.optJSONArray("parts")?.objects().orEmpty()
    val text = parts.filter { !it.optBoolean("thought") && !it.isNull("text") }
        .joinToString("") { it.optString("text") }.takeIf(String::isNotBlank)
    val calls = parts.mapIndexedNotNull { index, part ->
        val function = part.optJSONObject("functionCall") ?: return@mapIndexedNotNull null
        val name = function.optNonBlank("name") ?: return@mapIndexedNotNull null
        WireToolCall(function.optNonBlank("id") ?: "call_$index", name, function.optJSONObject("args")?.toString() ?: "{}",
            part.optNonBlank("thoughtSignature")?.let { part.optString("thoughtSignature") })
    }
    return WireTurn.AssistantTurn(text, calls)
}

private fun httpError(code: Int): String = when (code) {
    401, 403 -> "HTTP $code：API Key 无效或无权访问。"
    404 -> "HTTP 404：端点路径或模型不存在。"
    429 -> "HTTP 429：请求限流或额度不足。"
    in 500..599 -> "HTTP $code：模型服务端错误。"
    in 300..399 -> "HTTP $code：服务要求重定向，请直接配置目标端点。"
    else -> "HTTP $code：模型请求失败。"
}

private fun networkError(error: Exception): String = when (error) {
    is SocketTimeoutException -> "连接或读取模型响应超时。"
    is SSLException -> "TLS 握手失败，请检查证书与 HTTPS 配置。"
    is IOException -> error.message?.takeIf { it.startsWith("TLS") || it.startsWith("连接或") || it.startsWith("服务端响应") ||
        it.startsWith("网络不可达") || it.startsWith("模型请求失败") }
        ?: "网络不可达或连接失败。${error.message.orEmpty()}"
    else -> "模型请求失败。${error.message.orEmpty()}"
}
