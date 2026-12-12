"""User-bound DPAPI storage. A failed seal never replaces the previous file."""

from base64 import b64decode, b64encode
import ctypes as ct
from ctypes import wintypes as win
from dataclasses import fields
import json
import os
from pathlib import Path
from tempfile import NamedTemporaryFile

from .llm_client import validate_config
from .models import AgentConfig


CRYPTPROTECT_UI_FORBIDDEN = 0x01


class _Blob(ct.Structure):
    _fields_ = [("size", win.DWORD), ("data", ct.POINTER(ct.c_ubyte))]


def _dpapi(data: bytes, *, encrypt: bool) -> bytes:
    if os.name != "nt":
        raise RuntimeError("此系统无法使用 Windows DPAPI。")
    crypt = ct.WinDLL("crypt32.dll", use_last_error=True)
    free = ct.WinDLL("kernel32.dll", use_last_error=True).LocalFree
    free.argtypes, free.restype = [ct.c_void_p], ct.c_void_p
    call = crypt.CryptProtectData if encrypt else crypt.CryptUnprotectData
    blob = ct.POINTER(_Blob)
    description = win.LPCWSTR if encrypt else ct.POINTER(win.LPWSTR)
    call.argtypes = [blob, description, blob, ct.c_void_p, ct.c_void_p, win.DWORD, blob]
    call.restype = win.BOOL
    buf = (ct.c_ubyte * len(data)).from_buffer_copy(data)
    source, result = _Blob(len(data), buf), _Blob()
    try:
        if not call(ct.byref(source), None, None, None, None, CRYPTPROTECT_UI_FORBIDDEN, ct.byref(result)):
            raise ct.WinError(ct.get_last_error())
        if not result.data or not result.size:
            raise RuntimeError("DPAPI 返回空数据。")
        return ct.string_at(result.data, result.size)
    finally:
        ct.memset(buf, 0, len(data))
        if result.data:
            ct.memset(result.data, 0, result.size)
            free(result.data)


class AgentConfigStore:
    def __init__(self, config_path: Path | None = None, *, encrypt=None, decrypt=None):
        root = Path(os.environ.get("LOCALAPPDATA") or Path.home())
        self.config_path = Path(config_path) if config_path is not None else root / "LeafDropAI" / "agent_config.json"
        self._encrypt = encrypt or (lambda data: _dpapi(data, encrypt=True))
        self._decrypt = decrypt or (lambda data: _dpapi(data, encrypt=False))

    def load(self) -> AgentConfig:
        try:
            text = self.config_path.read_text(encoding="utf-8-sig")
        except FileNotFoundError:
            return AgentConfig()
        except UnicodeDecodeError:
            raise ValueError("Agent 配置 JSON 编码无效。") from None
        if not text.strip():
            return AgentConfig()
        try:
            values = json.loads(text)
            if not isinstance(values, dict) or "api_key" in values:
                raise ValueError
            sealed = values.pop("api_key_dpapi_b64", "")
            if not isinstance(sealed, str):
                raise ValueError
            key = self._decrypt(b64decode(sealed, validate=True)).decode() if sealed else ""
            config = AgentConfig(**values, api_key=key)
            validate_config(config, require_key=False)
            return config
        except (TypeError, ValueError):
            raise ValueError("Agent 配置 JSON 损坏或配置字段无效。") from None

    def save(self, config: AgentConfig):
        validate_config(config, require_key=False)
        values = {f.name: getattr(config, f.name) for f in fields(config) if f.name != "api_key"}
        sealed = ""
        if config.api_key:
            raw = config.api_key.encode()
            try:
                encrypted = self._encrypt(raw)
                if not isinstance(encrypted, bytes) or not encrypted or encrypted == raw:
                    raise RuntimeError
                sealed = b64encode(encrypted).decode("ascii")
            except Exception:
                raise RuntimeError("DPAPI 加密失败，未保存配置。") from None
        values["api_key_dpapi_b64"] = sealed
        target = self.config_path
        target.parent.mkdir(parents=True, exist_ok=True)
        stream = NamedTemporaryFile(mode="w", encoding="utf-8", dir=target.parent, delete=False,
                                    prefix=target.name + ".")
        tmp = Path(stream.name)
        try:
            with stream:
                json.dump(values, stream, ensure_ascii=False, indent=2, allow_nan=False)
                stream.flush()
                os.fsync(stream.fileno())
            os.replace(tmp, target)
        finally:
            tmp.unlink(missing_ok=True)
