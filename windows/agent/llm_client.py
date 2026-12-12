"""Synchronous, cancellable HTTP for OpenAI-compatible and native Gemini models."""

from concurrent.futures import CancelledError
from dataclasses import dataclass, field
import http.client
from ipaddress import ip_address
import json
import re
import socket
import ssl
from threading import Event, Lock
from typing import Protocol
from urllib.parse import quote, quote_plus, unquote, urlsplit

from .models import AgentConfig, ApiProtocol, AssistantTurn, WireToolCall


def validate_endpoint_url(base_url, allow_local_http=False):
    value = base_url.strip()
    if not value or re.search(r"[\s\x00-\x1f\x7f\\?#]", value):
        raise ValueError("Base URL 不得含空白、查询参数或片段。")
    try:
        uri = urlsplit(value)
        host, port = uri.hostname, uri.port
        if not host or "@" in uri.netloc or "%" in host or uri.netloc.endswith(":") or port == 0:
            raise ValueError
        if ":" in host or re.fullmatch(r"[\d.]+", host):
            ip_address(host)
            if ":" in host and not re.fullmatch(r"\[[\da-fA-F:.]+\](?::\d+)?", uri.netloc):
                raise ValueError
        elif len(host) > 253 or not all(
            re.fullmatch("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?", part) for part in host.rstrip(".").split(".")
        ) or host.endswith("..") or "[" in uri.netloc:
            raise ValueError
    except ValueError:
        raise ValueError("Base URL 主机或端口无效，禁止用户名和密码。") from None
    local = allow_local_http is True and uri.scheme == "http" and host in ("localhost", "127.0.0.1", "10.0.2.2")
    if uri.scheme != "https" and not local:
        raise ValueError("请使用 HTTPS，本机 HTTP 仅限显式开启的本地端点。")
    return uri


_HEADER = re.compile(r"""(?i)(?:\bBearer[ \t]+|\b(?:x-goog-api-key|api[ _-]?key|access[_-]?token|token|secret)["']?\s*[:=]\s*["']?)[^\s"'<>;,\\]+""")
_QUERY = re.compile(r"""(?i)([?&](?:key|api[_-]?key|access[_-]?token|token|auth|secret)=)[^&#\s"'<>\\]+""")


def redact_secret(text, api_key=""):
    # Identify headers before replacing short keys: a one-letter key may also
    # occur inside "Bearer", "x-goog-api-key" or a query parameter name.
    safe = _HEADER.sub("***", _QUERY.sub(r"\1***", str(text)))
    for key in dict.fromkeys((api_key, api_key.strip())):
        if key:
            variants = {key, quote(key, safe=""), quote_plus(key, safe=""),
                        json.dumps(key)[1:-1], json.dumps(key, ensure_ascii=False)[1:-1]}
            for value in sorted(variants, key=len, reverse=True):
                safe = safe.replace(value, "***")
                if "%" in value:
                    safe = safe.replace(re.sub("%[A-F0-9]{2}", lambda m: m[0].lower(), value), "***")
    return safe


def validate_config(config: AgentConfig, require_key=True):
    uri = validate_endpoint_url(config.base_url, config.allow_local_http)
    key = config.api_key.strip()
    if not config.model.strip() or (config.protocol == ApiProtocol.GEMINI_NATIVE and
                                    not config.model.strip().removeprefix("models/")):
        raise ValueError("请填写模型名。")
    if require_key and config.requires_api_key and not key:
        raise ValueError("请填写 API Key。")
    if any(not 33 <= ord(c) <= 126 for c in key):
        raise ValueError("API Key 含无效字符。")
    for value in (config.base_url, unquote(uri.path), config.model, config.preset_id):
        if (key and key == value.strip()) or redact_secret(value, key if len(key) >= 4 else "") != value:
            raise ValueError("请仅在 API Key 输入框填写密钥。")
    return uri


def _stop(connection, sock):
    # getresponse may already have detached the socket for Connection: close.
    sock = sock or getattr(connection, "sock", None)
    if sock is not None:
        try:
            sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        # On Windows shutdown alone can leave recv blocked while HTTPResponse
        # owns a makefile reference. Detach first to prevent a second OS close.
        if isinstance(sock, socket.socket):
            try:
                handle = sock.detach()
                if handle != -1:
                    socket.close(handle)
            except OSError:
                pass
    connection.close()


class CancelToken:
    def __init__(self):
        self._event = Event()
        self._lock = Lock()
        self._active = {}

    @property
    def cancelled(self):
        return self._event.is_set()

    def check(self):
        if self.cancelled:
            raise CancelledError("请求已取消。")

    def register(self, connection):
        sock = getattr(connection, "sock", None)
        with self._lock:
            if not self.cancelled:
                self._active[connection] = sock
                return
        _stop(connection, sock)
        self.check()

    def unregister(self, connection):
        with self._lock:
            self._active.pop(connection, None)

    def cancel(self):
        with self._lock:
            self._event.set()
            active, self._active = self._active, {}
        for connection, sock in active.items():
            _stop(connection, sock)


@dataclass(frozen=True, repr=False)
class HttpExchangeRequest:
    url: str
    headers: dict
    body_json: str


@dataclass(frozen=True)
class HttpExchangeResponse:
    status_code: int
    body: str = field(repr=False)


class LlmTransport(Protocol):
    def post_json(self, request: HttpExchangeRequest, cancel_token: CancelToken) -> HttpExchangeResponse: ...


def _http_error(code):
    detail = {401: "鉴权失败，API Key 无效。", 403: "鉴权失败，无权访问。", 404: "端点路径或模型不存在。",
              429: "请求限流或额度不足。"}.get(code, "模型请求失败。")
    if 300 <= code < 400:
        detail = "拒绝重定向，请直接配置目标端点。"
    return OSError(f"HTTP {code} {detail}")


class HttpClientTransport:
    def __init__(self, timeout=60):
        self.timeout = timeout

    def post_json(self, request, cancel_token=None):
        token = cancel_token or CancelToken()
        token.check()
        uri = validate_endpoint_url(request.url, allow_local_http=True)
        args = (uri.hostname, uri.port)
        if uri.scheme == "https":
            conn = http.client.HTTPSConnection(*args, timeout=self.timeout, context=ssl.create_default_context())
        else:
            conn = http.client.HTTPConnection(*args, timeout=self.timeout)
        token.register(conn)
        try:
            conn.request("POST", uri.path or "/", body=request.body_json.encode(),
                         headers={"Content-Type": "application/json", **request.headers})
            token.register(conn)
            with conn.getresponse() as response:
                if 300 <= response.status < 400:
                    raise _http_error(response.status)
                payload = response.read(8 * 1024**2 + 1)
                if len(payload) > 8 * 1024**2:
                    raise OSError("服务端响应过大。")
                return HttpExchangeResponse(response.status, payload.decode("utf-8", errors="replace"))
        finally:
            token.unregister(conn)
            conn.close()
            token.check()


def _safe(data, key):
    if isinstance(data, dict):
        result = {}
        for name, value in data.items():
            if name == "thoughtSignature":
                if not isinstance(value, str) or redact_secret(value, key) != value:
                    raise ValueError("模型工具签名含敏感内容。")
                result[name] = value
            elif name.lower() in {"api_key", "apikey", "x-goog-api-key", "authorization", "access_token", "secret"}:
                result[name] = "***"
            else:
                result[redact_secret(name, key) if len(key) >= 4 else name] = _safe(value, key)
        return result
    if isinstance(data, (list, tuple)):
        return [_safe(v, key) for v in data]
    return redact_secret(data, key) if isinstance(data, str) else data


def safe_json(value, key):
    """Redact decoded strings so escaped tool arguments stay valid JSON."""
    if isinstance(value, str):
        try:
            value = json.loads(value)
        except ValueError:
            return redact_secret(value, key)
    return json.dumps(_safe(value, key), ensure_ascii=False, allow_nan=False)


def _openai(config, prompt, turns, tools):
    messages = [{"role": "system", "content": prompt}]
    for turn in turns:
        if isinstance(turn, AssistantTurn):
            msg = {"role": "assistant", "content": redact_secret(turn.text, config.api_key) if turn.text else None}
            if turn.tool_calls:
                msg["tool_calls"] = [
                    {"id": redact_secret(c.id, config.api_key), "type": "function",
                     "function": {"name": redact_secret(c.name, config.api_key),
                                  "arguments": safe_json(c.arguments_json, config.api_key)}}
                    for c in turn.tool_calls
                ]
        else:
            msg = dict(turn)
            if msg.get("role") == "tool":
                msg.pop("name", None)
                msg["tool_call_id"] = redact_secret(msg["tool_call_id"], config.api_key)
                msg["content"] = safe_json(msg["content"], config.api_key)
            else:
                msg["content"] = redact_secret(msg["content"], config.api_key)
        messages.append(msg)
    body = dict(model=config.model.strip(), temperature=config.temperature, messages=messages)
    if tools:
        body.update(tools=[dict(type="function", function=t) for t in tools], tool_choice="auto")
    return body


def _gemini(config, prompt, turns, tools):
    contents = []
    for turn in turns:
        if isinstance(turn, AssistantTurn):
            role = "model"
            parts = list(turn.parts)
            if not parts:
                if turn.text:
                    parts.append({"text": turn.text})
                for c in turn.tool_calls:
                    part = {"functionCall": {"name": c.name, "args": json.loads(c.arguments_json)}}
                    if c.thought_signature is not None:
                        part["thoughtSignature"] = c.thought_signature
                    parts.append(part)
        elif turn["role"] == "tool":
            role = "user"
            result = json.loads(safe_json(turn["content"], config.api_key))
            parts = [{"functionResponse": {"name": turn["name"], "response": {"result": result}}}]
        else:
            role = "model" if turn["role"] == "assistant" else "user"
            parts = [{"text": turn["content"]}]
        if not contents or contents[-1]["role"] != role:
            contents.append({"role": role, "parts": []})
        contents[-1]["parts"].extend(_safe(parts, config.api_key))
    body = dict(systemInstruction={"parts": [{"text": prompt}]}, contents=contents,
                generationConfig={"temperature": config.temperature})
    if tools:
        body["tools"] = [{"functionDeclarations": list(tools)}]
    return body


def _parse(body, gemini, key):
    calls, parts = [], ()
    if gemini:
        if body.get("promptFeedback", {}).get("blockReason"):
            raise ValueError("Gemini 拒绝处理该请求。")
        parts = tuple(_safe(body["candidates"][0]["content"]["parts"], key))
        text = "".join(p.get("text", "") for p in parts if not p.get("thought"))
        for i, part in enumerate(parts):
            if fn := part.get("functionCall"):
                calls.append(WireToolCall(fn.get("id") or f"call_{i}", fn["name"],
                                          safe_json(fn.get("args", {}), key), part.get("thoughtSignature")))
    else:
        msg = body["choices"][0]["message"]
        text = msg.get("content") or ""
        if isinstance(text, list):
            text = "".join(p.get("text", "") for p in text if p.get("type") == "text")
        for i, call in enumerate(msg.get("tool_calls") or []):
            fn = call["function"]
            calls.append(WireToolCall(redact_secret(call.get("id") or f"call_{i}", key),
                                      redact_secret(fn["name"], key), safe_json(fn.get("arguments", {}), key)))
    if not text.strip() and not calls:
        raise ValueError("模型未返回文字或工具调用。")
    return AssistantTurn(redact_secret(text, key), tuple(calls), parts)


class LlmClient:
    def __init__(self, transport: LlmTransport | None = None):
        self.transport = transport or HttpClientTransport()

    def complete(self, config, system_prompt, turns, tools, cancel_token=None):
        token = cancel_token or CancelToken()
        token.check()
        key = config.api_key.strip()
        try:
            endpoint = validate_config(config).geturl().rstrip("/")
            gemini = config.protocol == ApiProtocol.GEMINI_NATIVE
            prompt = redact_secret(system_prompt, key)
            if gemini:
                model = quote(config.model.strip().removeprefix("models/"), safe="")
                url = f"{endpoint}/models/{model}:generateContent"
                headers = {"x-goog-api-key": key}
                body = _gemini(config, prompt, turns, tools)
            else:
                url = endpoint if endpoint.endswith("/chat/completions") else endpoint + "/chat/completions"
                headers = {"Authorization": "Bearer " + key} if key else {}
                body = _openai(config, prompt, turns, tools)
            request = HttpExchangeRequest(url, headers, json.dumps(body, ensure_ascii=False, allow_nan=False))
            response = self.transport.post_json(request, token)
            token.check()
            code = response.status_code
            if not 200 <= code < 300:
                if 300 <= code < 400:
                    raise _http_error(code)
                raise OSError(f"{_http_error(code)} {redact_secret(response.body, key)[:2048]}")
            return _parse(json.loads(response.body), gemini, key)
        except CancelledError:
            raise
        except Exception as error:
            token.check()
            if isinstance(error, ssl.SSLError):
                message = "TLS 握手失败，请检查证书与 HTTPS 配置。"
            elif isinstance(error, TimeoutError):
                message = "网络连接或读取超时。"
            elif isinstance(error, (KeyError, IndexError, TypeError, AttributeError, json.JSONDecodeError)):
                message = "服务返回了无效 JSON 或缺少模型消息。"
            elif isinstance(error, (ValueError, OSError)) and not isinstance(error, ConnectionError):
                message = str(error)
                if isinstance(error, OSError) and not message.startswith("HTTP "):
                    message = "网络错误 · " + message
            else:
                message = "网络请求失败 · " + str(error)
            raise OSError(redact_secret(message, key)) from None

    def test_connection(self, config, cancel_token=None) -> tuple[bool, str]:
        try:
            self.complete(config, "连接测试，请仅回复 OK。", [{"role": "user", "content": "OK?"}], [], cancel_token)
            return True, redact_secret(f"连接成功 · {config.model}", config.api_key)
        except CancelledError:
            raise
        except Exception as error:
            return False, redact_secret(f"连接失败 · {error}", config.api_key)


def complete(config, system_prompt, turns, tools, cancel_token=None):
    return LlmClient().complete(config, system_prompt, turns, tools, cancel_token)


def test_connection(config, cancel_token=None):
    return LlmClient().test_connection(config, cancel_token)


test_connection.__test__ = False
