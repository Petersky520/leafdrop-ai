package com.leafdrop.ai.agent

enum class ApiProtocol(val label: String) {
    OPENAI_COMPATIBLE("OpenAI 兼容"),
    GEMINI_NATIVE("Gemini 原生"),
}

data class ProviderPreset(
    val id: String,
    val name: String,
    val protocol: ApiProtocol,
    val defaultBaseUrl: String,
    val defaultModel: String,
    val requiresApiKey: Boolean = true,
    val defaultAllowLocalHttp: Boolean = false,
)

val PROVIDER_PRESETS: List<ProviderPreset> = listOf(
    ProviderPreset("deepseek", "DeepSeek", ApiProtocol.OPENAI_COMPATIBLE, "https://api.deepseek.com/v1", "deepseek-chat"),
    ProviderPreset("qwen", "通义千问 DashScope", ApiProtocol.OPENAI_COMPATIBLE,
        "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-plus"),
    ProviderPreset("siliconflow", "硅基流动 SiliconFlow", ApiProtocol.OPENAI_COMPATIBLE,
        "https://api.siliconflow.cn/v1", "Qwen/Qwen2.5-72B-Instruct"),
    ProviderPreset("moonshot", "Moonshot Kimi", ApiProtocol.OPENAI_COMPATIBLE, "https://api.moonshot.cn/v1", "moonshot-v1-8k"),
    ProviderPreset("zhipu", "智谱 GLM", ApiProtocol.OPENAI_COMPATIBLE, "https://open.bigmodel.cn/api/paas/v4", "glm-4-plus"),
    ProviderPreset("openai", "OpenAI", ApiProtocol.OPENAI_COMPATIBLE, "https://api.openai.com/v1", "gpt-4o-mini"),
    ProviderPreset("gemini", "Google Gemini", ApiProtocol.GEMINI_NATIVE,
        "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash"),
    ProviderPreset("ollama", "本地 Ollama", ApiProtocol.OPENAI_COMPATIBLE, "http://10.0.2.2:11434/v1", "qwen2.5:7b",
        requiresApiKey = false, defaultAllowLocalHttp = true),
    ProviderPreset("custom", "自定义端点", ApiProtocol.OPENAI_COMPATIBLE, "", ""),
)

data class AgentConfig(
    val presetId: String = "deepseek",
    val protocol: ApiProtocol = ApiProtocol.OPENAI_COMPATIBLE,
    val baseUrl: String = "https://api.deepseek.com/v1",
    val apiKey: String = "",
    val model: String = "deepseek-chat",
    val temperature: Double = 0.2,
    val maxToolSteps: Int = 8,
    val readOnly: Boolean = false,
    val allowLocalHttp: Boolean = false,
) {
    val requiresApiKey: Boolean
        get() = protocol == ApiProtocol.GEMINI_NATIVE || PROVIDER_PRESETS.find { it.id == presetId }?.requiresApiKey != false

    override fun toString(): String = "AgentConfig(protocol=${protocol.name}, allowLocalHttp=$allowLocalHttp)"
}

data class ToolCallRecord(
    val id: String,
    val name: String,
    val argumentsJson: String,
    val resultSummary: String,
    val succeeded: Boolean,
    val durationMs: Long,
)

enum class PendingActionType {
    SWITCH_CASE, APPEND_MEASUREMENT, ADD_PHYSICAL_PAIR, EDIT_TRIALS, RESET_DATASET,
    EDIT_PHYSICAL_PAIR, REFIT, IMPORT, EXPORT,
}

data class PendingConfirmation(
    val id: String,
    val toolCallId: String,
    val toolName: String,
    val actionType: PendingActionType,
    val title: String,
    val summary: String,
    val argumentsJson: String,
)

enum class ChatRole { USER, ASSISTANT }

data class ChatMessage(
    val id: String,
    val role: ChatRole,
    val content: String,
    val toolCalls: List<ToolCallRecord> = emptyList(),
    val error: String? = null,
    val timestampMs: Long,
)

data class AgentUiState(
    val config: AgentConfig = AgentConfig(),
    val messages: List<ChatMessage> = emptyList(),
    val pendingConfirmation: PendingConfirmation? = null,
    val running: Boolean = false,
    val statusText: String? = null,
    val testingConnection: Boolean = false,
    val savingConfig: Boolean = false,
    val connectionStatus: String? = null,
)
