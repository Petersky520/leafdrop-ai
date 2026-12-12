"""Workspace contract. Ports publish immutable snapshots and compare before commit."""

from dataclasses import dataclass, field, replace
from threading import RLock
from typing import Protocol

import pandas as pd

from core.formulation_db import BUILTIN_CASES, load_builtin_dataset


def example_pairs():
    return tuple(dict(surface=s, reference_angle_deg=r, leafdrop_angle_deg=m, notes=n)
                 for s, r, m, n in (
                     ("洁净载玻片", 28.0, 28.7, "亲水表面示例"),
                     ("PMMA 标片", 71.0, 70.1, "聚合物表面示例"),
                     ("水稻叶对照", 118.0, 118.6, "蜡质叶面示例"),
                     ("Parafilm 石蜡膜", 106.0, 105.1, "疏水表面示例"),
                     ("PTFE 标片", 115.0, 116.1, "疏水标片示例"),
                     ("助剂处理叶", 42.0, 41.6, "润湿铺展示例"),
                 ))


@dataclass(frozen=True, eq=False)
class WorkspaceState:
    active_case: str = next(iter(BUILTIN_CASES))
    datasets: dict[str, tuple[pd.DataFrame, dict]] = field(
        default_factory=lambda: {k: load_builtin_dataset(k) for k in BUILTIN_CASES})
    custom_cases: frozenset = frozenset()
    measurement: dict | None = None
    sequence: dict | None = None
    fit_settings: dict = field(default_factory=dict)
    physical_pairs: tuple = field(default_factory=example_pairs)
    calibration: dict | None = None
    optimizer: dict | None = None
    model: object = field(default=None, repr=False)
    surface: dict | None = None
    backtest: dict | None = None
    ledger: dict | None = None
    adjuvants: dict | None = None

    @property
    def dataset(self):
        return self.datasets[self.active_case]

    @property
    def top_down(self):
        return ((self.measurement or {}).get("perspective_mode") == "TOP_DOWN_FALLBACK"
                or (self.sequence or {}).get("has_top_down_fallback", False))


class AgentWorkspacePort(Protocol):
    """Keep snapshot identity until a change. Commit on the owner thread atomically.

    File handlers open a system picker, recheck expected after selection, and
    return False on cancellation. No file name crosses the model boundary.
    """
    def snapshot(self) -> WorkspaceState: ...
    def commit(self, expected: WorkspaceState, **changes) -> None: ...
    def import_file(self, expected: WorkspaceState, kind: str, case_key: str) -> bool: ...
    def save_export(self, expected: WorkspaceState, kind: str) -> bool: ...


class MemoryWorkspace:
    """Reference implementation without file access for tests and headless use."""

    def __init__(self, state=None):
        self._state = state or WorkspaceState()
        self._lock = RLock()

    def snapshot(self):
        with self._lock:
            return self._state

    def commit(self, expected, **changes):
        with self._lock:
            if self._state is not expected:
                raise ValueError("工作区已变化，请重新确认。")
            self._state = replace(expected, **changes)

    def import_file(self, expected, kind, case_key):
        raise RuntimeError("请在桌面端选择导入文件。")

    def save_export(self, expected, kind):
        raise RuntimeError("请在桌面端选择另存为位置。")
