"""Protocol, secret handling and cancellation tests. No external endpoint."""

from concurrent.futures import CancelledError, ThreadPoolExecutor
from dataclasses import replace
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
import ssl
from threading import Event, Thread
from urllib.parse import quote

import pytest

from agent.config_store import AgentConfigStore
from agent.llm_client import (
    CancelToken, HttpExchangeResponse, LlmClient, redact_secret, validate_endpoint_url,
)
from agent.models import AgentConfig, ApiProtocol, PROVIDER_PRESETS


KEY = "fake+test/only"
CONFIG = AgentConfig(api_key=KEY)


class Transport:
    def __init__(self, *responses):
        self.responses, self.requests = iter(responses), []

    def post_json(self, request, cancel_token):
        self.requests.append(request)
        response = next(self.responses)
        if isinstance(response, Exception):
            raise response
        return response


def response(body):
    return HttpExchangeResponse(200, json.dumps(body))


def test_presets_and_secret_repr():
    assert len(PROVIDER_PRESETS) == len({p.id for p in PROVIDER_PRESETS}) == 9
    ollama = next(p for p in PROVIDER_PRESETS if p.id == "ollama")
    assert ollama.default_base_url == "http://127.0.0.1:11434/v1"
    assert not ollama.requires_api_key and ollama.default_allow_local_http
    assert "api_key" not in repr(CONFIG) and KEY not in str(CONFIG)
    for bad in (True, 0, 25, 1.5):
        with pytest.raises(ValueError):
            replace(CONFIG, max_tool_steps=bad)


@pytest.mark.parametrize("url", [
    "http://example.com", "http://127.0.0.2:987", "http://[::1]", "ftp://localhost", "https://",
    "https://user:pw@example.org", "https://@example.org", "https://site:0", "https://site:65536",
    "https://host:abc", "https://site:", "https://site/path?", "https://site/#", "https://site?key=x",
    "https://invalid_host", "https://host\\x", "https://[::1]other", "https://test..site", "https://a\nb",
])
def test_endpoint_rejects_invalid_authority_or_transport(url):
    with pytest.raises(ValueError):
        validate_endpoint_url(url, True)


@pytest.mark.parametrize("host", ("localhost", "127.0.0.1", "10.0.2.2"))
def test_local_allowlist(host):
    url = f"http://{host}:11434/v1"
    with pytest.raises(ValueError):
        validate_endpoint_url(url, False)
    assert validate_endpoint_url(url, True).hostname == host
    assert validate_endpoint_url("https://[::1]:443/api").port == 443


@pytest.mark.parametrize("key", ("a", "x", "e", "xy", KEY, 'abc"d\\e', "中文 密钥"))
def test_redaction_including_escaped_keys(key):
    for variant in (key, json.dumps(key)[1:-1], quote(key, safe="")):
        assert variant not in redact_secret("value=" + variant, key)
    msg = "Bearer TEST1 x-goog-api-key: TEST2 ?key=TEST3&access_token=TEST4&token=TEST5"
    assert "TEST" not in redact_secret(msg, key)


def test_store_empty_corrupt_and_fail_closed(workspace_tmp, monkeypatch):
    path = workspace_tmp / "cfg.json"
    store = AgentConfigStore(path, encrypt=lambda b: b[::-1], decrypt=lambda b: b[::-1])
    assert store.load() == AgentConfig()
    path.write_text("  ")
    assert store.load() == AgentConfig()
    for bad in ("[", '{"api_key":"plain"}', '{"api_key_dpapi_b64":"!!!"}'):
        path.write_text(bad)
        with pytest.raises(ValueError, match="JSON"):
            store.load()
    store.save(CONFIG)
    saved = path.read_text()
    assert store.load() == CONFIG and KEY not in saved
    assert "api_key" not in json.loads(saved) and json.loads(saved)["api_key_dpapi_b64"]
    for hook in (lambda b: b, lambda b: b"", lambda b: 1/0):
        with pytest.raises(RuntimeError):
            AgentConfigStore(path, encrypt=hook).save(CONFIG)
        assert path.read_text() == saved
    monkeypatch.setattr(os, "replace", lambda *a: (_ for _ in ()).throw(OSError("locked")))
    with pytest.raises(OSError):
        store.save(replace(CONFIG, model="other"))
    assert list(workspace_tmp.iterdir()) == [path] and path.read_text() == saved


@pytest.mark.skipif(os.name != "nt", reason="Win32 DPAPI")
def test_dpapi_windows_real_roundtrip(workspace_tmp):
    store = AgentConfigStore(workspace_tmp / "cfg.json")
    store.save(CONFIG)
    assert store.load() == CONFIG
    assert KEY not in store.config_path.read_text()


def test_openai_wire_and_tool_result():
    message = {"content": None, "tool_calls": [{"id": "one", "function": {"name": "read", "arguments": {"a": 1}}}]}
    transport = Transport(response({"choices": [{"message": message}]}),
                          response({"choices": [{"message": {"content": [{"type": "text", "text": "ok"}]}}]}))
    client = LlmClient(transport)
    turns = [{"role": "user", "content": "hello " + KEY}]
    reply = client.complete(CONFIG, KEY, turns, [{"name": "read"}])
    first = transport.requests[0]
    assert first.url == CONFIG.base_url + "/chat/completions"
    assert first.headers == {"Authorization": "Bearer " + KEY}
    assert KEY not in repr(first) and KEY not in first.body_json
    assert json.loads(first.body_json)["tools"][0]["type"] == "function"
    assert json.loads(reply.tool_calls[0].arguments_json) == {"a": 1}
    turns.extend([reply, {"role": "tool", "tool_call_id": "one", "name": "read", "content": '{"ok":true}'}])
    assert client.complete(CONFIG, "", turns, []).text == "ok"
    body = json.loads(transport.requests[-1].body_json)
    assert "tools" not in body
    assert body["messages"][-2]["tool_calls"][0]["id"] == body["messages"][-1]["tool_call_id"]


def test_gemini_preserves_signature_and_order():
    cfg = replace(CONFIG, protocol=ApiProtocol.GEMINI_NATIVE, model="models/a/b c")
    parts = [{"text": "internal", "thought": True, "thoughtSignature": "sig1"},
             {"functionCall": {"name": "read", "args": {"limit": 1}}, "thoughtSignature": " A/+b== "}]
    transport = Transport(response({"candidates": [{"content": {"parts": parts}}]}),
                          response({"candidates": [{"content": {"parts": [{"text": "ok"}]}}]}))
    client = LlmClient(transport)
    turns = [{"role": "user", "content": "hello"}]
    reply = client.complete(cfg, "test", turns, [{"name": "read"}])
    assert "internal" not in reply.text and reply.tool_calls[0].thought_signature == " A/+b== "
    req = transport.requests[0]
    assert req.headers == {"x-goog-api-key": KEY}
    assert req.url.endswith("/models/a%2Fb%20c:generateContent") and "?" not in req.url
    assert "functionDeclarations" in json.loads(req.body_json)["tools"][0]
    turns.extend([reply, {"role": "tool", "name": "read", "tool_call_id": "x", "content": '{"ok":true}'}])
    assert client.complete(cfg, "test", turns, []).text == "ok"
    contents = json.loads(transport.requests[-1].body_json)["contents"]
    assert contents[-2]["parts"] == parts
    assert contents[-1]["parts"][0]["functionResponse"]["response"]["result"] == {"ok": True}
    parts[1]["thoughtSignature"] = KEY
    with pytest.raises(OSError, match="签名"):
        LlmClient(Transport(response({"candidates": [{"content": {"parts": parts}}]}))).complete(cfg, "", [], [])


@pytest.mark.parametrize(("error", "detail"), [
    (HttpExchangeResponse(401, KEY), "鉴权"), (HttpExchangeResponse(404, KEY), "模型"),
    (HttpExchangeResponse(503, KEY), "HTTP 503"), (ssl.SSLError(KEY), "TLS"),
    (TimeoutError(KEY), "超时"), (ConnectionError(KEY), "网络"), (HttpExchangeResponse(200, "!"), "JSON"),
])
def test_test_connection_diagnostics(error, detail):
    ok, msg = LlmClient(Transport(error)).test_connection(CONFIG)
    assert not ok and detail in msg and KEY not in msg


@pytest.fixture
def local_server():
    entered, release, paths = Event(), Event(), []

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_POST(self):
            paths.append(self.path)
            self.rfile.read(int(self.headers["Content-Length"]))
            if self.path.startswith("/wait"):
                self.send_response(200)
                self.send_header("Connection", "close")
                self.send_header("Content-Length", "50")
                self.end_headers()
                entered.set()
                release.wait(5)
            else:
                self.send_response(int(self.path.split("/")[1]))
                self.send_header("Location", "/200/should-never-be-visited")
                self.end_headers()

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    thread = Thread(target=server.serve_forever, kwargs={"poll_interval": .03}, daemon=True)
    thread.start()
    try:
        yield f"http://127.0.0.1:{server.server_port}", entered, paths
    finally:
        release.set()
        server.shutdown()
        server.server_close()
        thread.join()


def test_real_transport_never_redirects(local_server):
    base, _, paths = local_server
    for code in (301, 302, 303, 307, 308):
        cfg = replace(CONFIG, allow_local_http=True, base_url=f"{base}/{code}")
        ok, error = LlmClient().test_connection(cfg)
        assert not ok and "重定向" in error and str(code) in error
    assert len(paths) == 5 and not any("should-never" in v for v in paths)


def test_cancel_interrupts_blocked_read(local_server):
    base, entered, _ = local_server
    cfg = replace(CONFIG, allow_local_http=True, base_url=base + "/wait")
    token = CancelToken()
    with ThreadPoolExecutor(1) as pool:
        future = pool.submit(LlmClient().test_connection, cfg, token)
        assert entered.wait(3)
        token.cancel()
        with pytest.raises(CancelledError):
            future.result(timeout=2)
    with pytest.raises(CancelledError):
        LlmClient().test_connection(cfg, token)


def test_short_secret_preserves_protocol_structure_and_valid_tool_json():
    from agent.llm_client import safe_json

    cfg = replace(CONFIG, api_key="a")
    transport = Transport(response({"choices": [{"message": {"content": "OK"}}]}))
    client = LlmClient(transport)
    turns = [{"role": "assistant", "content": "a"},
             {"role": "tool", "tool_call_id": "id", "content": '{"secret":"private","n":1,"value":"a"}'}]
    assert client.complete(cfg, "test", turns, []).text == "OK"
    messages = json.loads(transport.requests[0].body_json)["messages"]
    assert messages[1] == {"role": "assistant", "content": "***"}
    assert json.loads(messages[2]["content"]) == {"secret": "***", "n": 1, "value": "***"}
    assert KEY not in safe_json({KEY: KEY}, KEY)
    assert "private" not in redact_secret("API Key: private", "")


def test_store_rejects_keys_in_metadata_and_malformed_encoding(workspace_tmp):
    store = AgentConfigStore(workspace_tmp / "config.json")
    with pytest.raises(ValueError):
        store.save(replace(CONFIG, model="model/" + KEY))
    assert not store.config_path.exists()
    store.config_path.write_bytes(b"\xff\xfe\x00")
    with pytest.raises(ValueError, match="JSON"):
        store.load()


def test_gemini_refuses_blocked_or_empty_responses():
    cfg = replace(CONFIG, protocol=ApiProtocol.GEMINI_NATIVE)
    for bad in ({"promptFeedback": {"blockReason": "blocked"}},
                {"candidates": [{"content": {"parts": []}}]}):
        assert not LlmClient(Transport(response(bad))).test_connection(cfg)[0]


def test_real_client_resumes_with_exact_gemini_signature():
    from agent.orchestrator import AgentOrchestrator
    from agent.workspace import MemoryWorkspace

    ws = MemoryWorkspace()
    signature = "opaque+part/=="
    part = {"thoughtSignature": signature, "functionCall": {"name": "request_add_physical_pair", "args": {
        "surface": "实测", "reference_angle_deg": 79, "leafdrop_angle_deg": 80}}}
    transport = Transport(response({"candidates": [{"content": {"parts": [part]}}]}),
                          response({"candidates": [{"content": {"parts": [{"text": "已添加"}]}}]}))
    agent = AgentOrchestrator(ws, LlmClient(transport))
    cfg = replace(CONFIG, protocol=ApiProtocol.GEMINI_NATIVE)
    paused = agent.send_message(cfg, "记录配对")
    assert paused.confirmation and signature not in repr(paused)
    result = agent.resolve_confirmation(True)
    assert result.message.content == "已添加" and result.message.tool_calls[0].succeeded
    request = json.loads(transport.requests[-1].body_json)
    assert request["contents"][-2]["parts"] == [part]
    assert request["contents"][-1]["parts"][0]["functionResponse"]["response"]["result"]["status"] == "ok"
    assert KEY not in transport.requests[-1].body_json
