"""Shared, UI-independent agent configuration and conversation records."""

from dataclasses import dataclass, field
from enum import StrEnum
from time import time
from uuid import uuid4


class ApiProtocol(StrEnum):
    OPENAI_COMPATIBLE = "OPENAI_COMPATIBLE"
    GEMINI_NATIVE = "GEMINI_NATIVE"


@dataclass(frozen=True)
class ProviderPreset:
    id: str
    name: str
    protocol: ApiProtocol
    default_base_url: str
    default_model: str
    requires_api_key: bool = True
    default_allow_local_http: bool = False


_OPENAI = ApiProtocol.OPENAI_COMPATIBLE
PROVIDER_PRESETS = (
    ProviderPreset("deepseek", "DeepSeek", _OPENAI, "https://api.deepseek.com/v1", "deepseek-chat"),
    ProviderPreset("qwen", "通义千问 DashScope", _OPENAI, "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-plus"),
    ProviderPreset("siliconflow", "硅基流动 SiliconFlow", _OPENAI, "https://api.siliconflow.cn/v1", "Qwen/Qwen2.5-72B-Instruct"),
    ProviderPreset("moonshot", "Moonshot Kimi", _OPENAI, "https://api.moonshot.cn/v1", "moonshot-v1-8k"),
    ProviderPreset("zhipu", "智谱 GLM", _OPENAI, "https://open.bigmodel.cn/api/paas/v4", "glm-4-plus"),
    ProviderPreset("openai", "OpenAI", _OPENAI, "https://api.openai.com/v1", "gpt-4o-mini"),
    ProviderPreset("gemini", "Google Gemini", ApiProtocol.GEMINI_NATIVE,
                   "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash"),
    ProviderPreset("ollama", "本地 Ollama", _OPENAI, "http://127.0.0.1:11434/v1", "qwen2.5:7b", False, True),
    ProviderPreset("custom", "自定义端点", _OPENAI, "", ""),
)


@dataclass(frozen=True, repr=False)
class AgentConfig:
    preset_id: str = "deepseek"
    protocol: ApiProtocol = _OPENAI
    base_url: str = "https://api.deepseek.com/v1"
    api_key: str = ""
    model: str = "deepseek-chat"
    temperature: float = 0.2
    max_tool_steps: int = 8
    read_only: bool = False
    allow_local_http: bool = False

    def __post_init__(self):
        object.__setattr__(self, "protocol", ApiProtocol(self.protocol))
        if not all(isinstance(s, str) for s in (self.model, self.preset_id, self.api_key, self.base_url)):
            raise ValueError("模型配置字段须为字符串。")
        if type(self.max_tool_steps) is not int or not 1 <= self.max_tool_steps <= 24:
            raise ValueError("工具调用上限须为 1 至 24 的整数。")
        if type(self.temperature) not in (int, float) or not 0 <= self.temperature <= 2:
            raise ValueError("温度须在 0 到 2 之间。")
        if type(self.read_only) is not bool or type(self.allow_local_http) is not bool:
            raise ValueError("只读与本机 HTTP 开关须为布尔值。")

    @property
    def requires_api_key(self):
        return self.protocol == ApiProtocol.GEMINI_NATIVE or self.preset_id != "ollama"

    def __repr__(self):
        return f"AgentConfig(protocol={self.protocol}, allow_local_http={self.allow_local_http})"


@dataclass(frozen=True)
class ToolCallRecord:
    id: str
    name: str
    arguments_json: str
    result_summary: str
    succeeded: bool
    duration_ms: int


class PendingActionType(StrEnum):
    SWITCH_CASE = "SWITCH_CASE"
    APPEND_MEASUREMENT = "APPEND_MEASUREMENT"
    ADD_PHYSICAL_PAIR = "ADD_PHYSICAL_PAIR"
    EDIT_TRIALS = "EDIT_TRIALS"
    RESET_DATASET = "RESET_DATASET"
    EDIT_PHYSICAL_PAIR = "EDIT_PHYSICAL_PAIR"
    REFIT = "REFIT"
    IMPORT = "IMPORT"
    EXPORT = "EXPORT"


@dataclass(frozen=True)
class PendingConfirmation:
    id: str
    tool_call_id: str
    tool_name: str
    action_type: PendingActionType
    title: str
    summary: str
    arguments_json: str


class ChatRole(StrEnum):
    USER = "user"
    ASSISTANT = "assistant"


@dataclass(frozen=True)
class ChatMessage:
    role: ChatRole
    content: str
    tool_calls: tuple[ToolCallRecord, ...] = ()
    error: str | None = None
    id: str = field(default_factory=lambda: uuid4().hex)
    timestamp_ms: int = field(default_factory=lambda: int(time()*1000))
    completed: bool = True


@dataclass(frozen=True)
class AgentTurnResult:
    message: ChatMessage | None = None
    confirmation: PendingConfirmation | None = None
    declined: bool = False


@dataclass(frozen=True)
class WireToolCall:
    id: str
    name: str
    arguments_json: str = "{}"
    thought_signature: str | None = field(default=None, repr=False)


@dataclass(frozen=True)
class AssistantTurn:
    text: str | None = None
    tool_calls: tuple[WireToolCall, ...] = ()
    # Preserve Gemini part ordering and signatures within this turn only.
    parts: tuple[dict, ...] = field(default=(), repr=False)
