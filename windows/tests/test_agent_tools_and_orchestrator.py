"""Exercise all 21 tools through a real in-memory port and a scripted model."""

import ast
from concurrent.futures import CancelledError
from dataclasses import replace
import json
from pathlib import Path

import numpy as np
import pandas as pd
import pytest

from agent.models import AgentConfig, AssistantTurn, ChatMessage, PendingConfirmation, WireToolCall
from agent.orchestrator import AgentOrchestrator, export_markdown_summary
from agent.tools import AGENT_TOOL_SPECS, READ_TOOLS, AgentTools
from agent.workspace import MemoryWorkspace
from core.contact_angle import DEMO_PRESETS, FIT_METHODS
from core.formulation_db import BUILTIN_CASES, DATA_DISCLAIMER


CASE, APPLE, OTHER = BUILTIN_CASES
KEY = "test-secret-example"
CONFIG = AgentConfig(api_key=KEY)
PAIR = dict(surface="测试样", reference_angle_deg=80, leafdrop_angle_deg=79.8, notes="外部数据")


class FakeWorkspace(MemoryWorkspace):
    def __init__(self):
        super().__init__()
        self.files = []
        self.accept = True

    def import_file(self, expected, kind, case_key):
        assert self.snapshot() is expected
        self.files.append((kind, case_key))
        return self.accept

    def save_export(self, expected, kind):
        assert self.snapshot() is expected
        self.files.append((kind,))
        return self.accept


@pytest.fixture
def ws():
    return FakeWorkspace()


def approve(t, name, **args):
    state = t.port.snapshot()
    preview = t.execute(name, args)
    assert isinstance(preview, PendingConfirmation) and preview.summary and preview.tool_name == name
    assert t.port.snapshot() is state
    return t.resolve_confirmation(True)


def test_backend_imports_are_ui_free():
    root = Path(__file__).resolve().parents[1]
    forbidden = {"PySide6", "PyQt5", "PyQt6", "tkinter", "streamlit", "plotly", "flask", "fastapi", "ui"}
    for package in ("core", "agent"):
        for path in (root / package).rglob("*.py"):
            for node in ast.walk(ast.parse(path.read_text(encoding="utf-8-sig"))):
                if isinstance(node, ast.Import):
                    assert not forbidden.intersection(n.name.split(".")[0] for n in node.names)
                elif isinstance(node, ast.ImportFrom):
                    assert (node.module or "").split(".")[0] not in forbidden


def test_read_only_schemas_and_runtime_are_both_restricted(ws, monkeypatch):
    t = AgentTools(ws)
    assert len({s["name"] for s in AGENT_TOOL_SPECS}) == 21 and len(READ_TOOLS) == 7
    read = {s["name"] for s in t.schemas(True)}
    assert "run_geometric" not in json.dumps(t.schemas(True)) and "fit_method" not in json.dumps(t.schemas(True))
    for spec in AGENT_TOOL_SPECS:
        if spec["name"] not in read:
            with pytest.raises(ValueError, match="只读"):
                t.execute(spec["name"], {}, read_only=True)
    monkeypatch.setattr("agent.workspace_analysis.run_benchmark_calibration", lambda **kw: pytest.fail("重算"))
    with pytest.raises(ValueError, match="只读"):
        t.execute("inspect_calibration", {"run_geometric": True}, read_only=True)
    assert t.execute("inspect_calibration", read_only=True)["geometric"] is None


def test_overview_cross_case_stats_pagination_and_materials(ws):
    t = AgentTools(ws)
    overview = t.execute("get_workspace_overview")
    assert overview["data_disclaimer"] == DATA_DISCLAIMER and len(overview["cases"]) == 3
    df, meta = ws.snapshot().datasets[APPLE]
    result = t.execute("query_formulation_data", dict(case_key=APPLE, limit=2, source="演示", descending=True))
    assert result["rows"][0]["objectives"]["contact_angle_deg"] == df.contact_angle_deg.max()
    assert result["next_offset"] == 2 and result["pareto_run_ids"] and result["total_count"] == len(df)
    assert result["objective_stats"]["encapsulation_eff_pct"]["mean"] == pytest.approx(df.encapsulation_eff_pct.mean())
    filtered = t.execute("query_formulation_data", dict(case_key=APPLE, run_id=1, max_angle_deg=180,
                                                        min_retention=0, sort_by="run_id"))
    assert filtered["matched_count"] == 1 and filtered["rows"][0]["run_id"] == 1
    assert ws.snapshot().active_case == CASE
    assert t.execute("query_formulation_data", dict(adjuvant_key="NP-10"))["matched_count"] == 4
    groups = t.execute("analyze_formulations")["groups"]
    assert len(groups) == 3 and groups[1]["primary"] == meta["primary_retention_col"]
    for option in ("material", "source"):
        data = t.execute("analyze_formulations", dict(group_by=option))
        assert sum(row["count"] for row in data["groups"]) == overview["sample_count"]
        assert all(r["sources"] and r["best_wetting_id"] and r["best_primary_id"] for r in data["groups"])
    matches = t.execute("search_green_adjuvants", dict(replace_key="NP-10", keyword="APG", allow_silicone=False))
    assert matches["recommendations"] and matches["replaces"]["key"] == "np_10"
    page = t.execute("read_analysis", dict(section="materials", limit=12, offset=12))
    assert page["count"] == 32 and len(page["materials"]) == 12 and page["next_offset"] == 24


def test_computations_publish_results_and_cache_pages(ws):
    t = AgentTools(ws)
    with pytest.raises(ValueError):
        t.execute("calculate_surface", dict(x="adjuvant_pct", y="shear_rpm", target="contact_angle_deg"))
    result = t.execute("run_bayesian_optimization", dict(batch_size=2, manual_excluded=["apg_0810"]))
    assert len(result["recommendations"]) == 2 and ws.snapshot().model is not None
    assert all(row["adjuvant_type"] != "apg_0810" for row in result["recommendations"])
    surface = t.execute("calculate_surface", dict(x="adjuvant_pct", y="oil_phase_pct", target="contact_angle_deg"))
    assert surface["minimum"][-1] < surface["maximum"][-1]
    assert len(t.execute("run_strategy_backtest", dict(n_seeds=1, n_budget=5))["summary"]) == 4
    t.execute("set_adjuvant_filters", dict(keyword="APG", max_eco_score=4.5, replace_key="NP-10"))
    assert t.execute("set_adjuvant_filters", dict(replace_key="none"))["filters"]["keyword"] == "APG"
    for section in ("optimizer", "surface", "backtest", "curves", "traces", "adjuvants"):
        data = t.execute("read_analysis", dict(section=section, limit=1), read_only=True)
        json.dumps(data, allow_nan=False)
        assert data["section"] == section
    assert len(t.execute("read_analysis", dict(section="traces"))["rows"][0]["run_ids"]) == 4
    approve(t, "request_switch_case", case_key=APPLE)
    assert ws.snapshot().active_case == APPLE and not ws.snapshot().optimizer and not ws.snapshot().backtest


def test_ledger_only_accepts_field_rates_and_edits_are_atomic(ws):
    t = AgentTools(ws)
    args = dict(baseline_run_id=1, optimized_run_id=2)
    with pytest.raises(ValueError, match="田间滞留率"):
        t.execute("calculate_field_ledger", args)
    before = ws.snapshot()
    df, _ = before.dataset
    changes = [dict(operation="update", run_id=i+1, objectives=dict(field_retention_pct=v))
               for i, v in enumerate((30, 60))]
    invalid = dict(operation="update", run_id=3, objectives=dict(contact_angle_deg=190))
    for batch in ([], changes + [invalid], changes + changes, changes * 11):
        with pytest.raises(ValueError):
            t.execute("request_edit_trials", dict(case_key=CASE, changes=batch))
        assert ws.snapshot() is before and "field_retention_pct" not in df
    approve(t, "request_edit_trials", case_key=CASE, changes=changes)
    row = ws.snapshot().dataset[0].iloc[0]
    assert row.measurement_source == df.measurement_source.iat[0] + " · 手工修订（AI 协助）"
    assert t.execute("calculate_field_ledger", args)["reduction_ratio_pct"] == 50
    assert t.execute("read_analysis", dict(section="ledger"))["baseline_retention_pct"] == 30
    approve(t, "request_edit_trials", case_key=CASE,
            changes=[dict(operation="update", run_id=1, clear_field_retention=True, note="复核")])
    assert pd.isna(ws.snapshot().dataset[0].field_retention_pct.iat[0]) and ws.snapshot().ledger is None
    with pytest.raises(ValueError, match="田间滞留率"):
        t.execute("calculate_field_ledger", args)
    assert t.execute("calculate_field_ledger", dict(args, baseline_retention_pct=15))["reduction_ratio_pct"] == 75
    approve(t, "request_reset_dataset", case_key=CASE)
    pd.testing.assert_frame_equal(ws.snapshot().dataset[0], df)


def test_trial_add_delete_and_concurrent_guard(ws):
    t = AgentTools(ws)
    sample = t.execute("query_formulation_data", dict(run_id=1))["rows"][0]
    add = dict(operation="add", params=sample["params"], objectives=sample["objectives"])
    delete = dict(operation="delete", run_id=1)
    r = approve(t, "request_edit_trials", case_key=CASE, changes=[add, delete])
    assert r["affected_ids"] == [33, 1] and r["sample_count"] == 32
    assert ws.snapshot().dataset[0].run_id.iat[-1] == 33
    t.execute("request_edit_trials", dict(case_key=CASE, changes=[add]))
    ws.snapshot().dataset[0].loc[0, "contact_angle_deg"] = 81
    with pytest.raises(ValueError, match="变化"):
        t.resolve_confirmation(True)
    with pytest.raises(ValueError):
        t.resolve_confirmation(True)


@pytest.mark.parametrize(("demo", "method"), tuple(zip(DEMO_PRESETS, FIT_METHODS)))
def test_refit_measurement_pages_and_append(ws, demo, method):
    t = AgentTools(ws)
    approve(t, "request_refit_measurement", demo=demo, fit_method=method.upper(), camera_pitch_deg=0)
    summary = t.execute("inspect_measurement")
    assert summary["measurement"]["method"] == method
    assert "original_bgr" not in json.dumps(summary) and "rotated_bgr" not in json.dumps(summary)
    assert len(t.execute("inspect_measurement", dict(section="contour", limit=3))["xy_px"]) == 3
    frames = t.execute("inspect_measurement", dict(section="frames", limit=3))
    assert frames["count"] == (8 if demo == "dynamic_spreading" else 0)
    row = t.execute("query_formulation_data", dict(limit=1))["rows"][0]
    result = approve(t, "request_append_measurement", params=row["params"], measured_retention=2)
    assert result["run_id"] == 33
    assert ws.snapshot().dataset[0].contact_angle_deg.iat[-1] == summary["measurement"]["theta_avg"]
    approve(t, "request_refit_measurement", camera_pitch_deg=36, baseline_tilt_deg=.1)
    assert "theta_avg" not in t.execute("inspect_measurement")["measurement"]
    with pytest.raises(ValueError, match="顶视"):
        t.execute("request_append_measurement", dict(params=row["params"]))
    change = dict(operation="update", run_id=1, objectives={"contact_angle_deg": 60})
    with pytest.raises(ValueError, match="顶视"):
        t.execute("request_edit_trials", dict(case_key=CASE, changes=[change]))


def test_calibration_pairs_and_stale_confirmation(ws):
    t = AgentTools(ws)
    report = t.execute("inspect_calibration", dict(run_geometric=True, fit_method="ELLIPSE", limit=2))
    assert len(report["geometric"]["records"]) == 15 and report["geometric"]["passed"]
    assert report["next_offset"] == 2 and report["physical_pairs"][0]["pair_id"] == 1
    assert approve(t, "request_add_physical_pair", **PAIR)["physical_statistics"]["count"] == 7
    approve(t, "request_edit_physical_pair", operation="update", pair_id=7, notes="")
    assert ws.snapshot().physical_pairs[-1]["notes"] == ""
    approve(t, "request_edit_physical_pair", operation="delete", pair_id=1)
    approve(t, "request_edit_physical_pair", operation="reset")
    assert t.execute("inspect_calibration", read_only=True)["example_count"] == 6
    t.execute("request_add_physical_pair", PAIR)
    ws.commit(ws.snapshot(), physical_pairs=())
    with pytest.raises(ValueError, match="重新确认"):
        t.resolve_confirmation(True)
    assert ws.snapshot().physical_pairs == ()


@pytest.mark.parametrize(("name", "args"), [
    ("request_import", {"kind": "CSV", "path": "private.csv"}),
    ("request_export", {"kind": "DATA_XLSX", "file": "private.xlsx"}),
    ("request_import", {"kind": "other.csv"}), ("request_export", {"kind": "IMAGE"}),
    ("request_switch_case", {"case_key": CASE}), ("request_refit_measurement", {"baseline_y_px": 31}),
    ("read_analysis", {"section": "materials", "limit": 41}), ("query_formulation_data", {"run_id": True}),
    ("request_edit_physical_pair", {"operation": "delete", "pair_id": 1, "notes": "invalid"}),
    ("request_add_physical_pair", dict(PAIR, reference_angle_deg=0)),
    ("run_bayesian_optimization", {"include_primary": False, "include_eco_cost": False}),
    ("request_export", {"kind": "WETTING_HTML"}),
])
def test_invalid_calls_do_not_mutate(ws, name, args):
    original = ws.snapshot()
    with pytest.raises(ValueError):
        AgentTools(ws).execute(name, args)
    assert ws.snapshot() is original and not ws.files


def test_pickers_only_receive_enumerated_values_after_confirmation(ws):
    t = AgentTools(ws)
    for kind in ("CSV", "XLSX", "IMAGE", "VIDEO"):
        approve(t, "request_import", kind=kind, case_key=CASE)
        assert ws.files[-1] == (kind, CASE)
    approve(t, "request_refit_measurement", demo="tilted_auto_level")
    for kind in ("DATA_XLSX", "ANNOTATED_PNG", "WETTING_HTML", "COMPREHENSIVE_XLSX", "CALIBRATION_CSV", "AGENT_MARKDOWN"):
        approve(t, "request_export", kind=kind)
        assert ws.files[-1] == (kind,)
    t.execute("request_import", dict(kind="CSV"))
    ws.commit(ws.snapshot(), active_case=APPLE)
    with pytest.raises(ValueError, match="变化"):
        t.resolve_confirmation(True)
    assert len(ws.files) == 10


class Script:
    def __init__(self, *answers):
        self.answers = iter(answers)
        self.history = []

    def complete(self, config, system_prompt, turns, tools, cancel_token):
        self.history.append((turns, tools))
        reply = next(self.answers)
        if isinstance(reply, Exception):
            raise reply
        return reply


def call(name, **args):
    return WireToolCall(name + "-id", name, json.dumps(args))


def test_pause_approve_and_context_only_keeps_six_text_pairs(ws):
    llm = Script(AssistantTurn(tool_calls=(call("get_workspace_overview"), call("request_add_physical_pair", **PAIR))),
                 *[AssistantTurn(f"答复{i} {KEY}") for i in range(9)])
    agent = AgentOrchestrator(ws, llm)
    paused = agent.send_message(CONFIG, "添加" + KEY)
    assert paused.confirmation and not paused.message and len(ws.snapshot().physical_pairs) == 6
    with pytest.raises(RuntimeError):
        agent.send_message(CONFIG, "新问题")
    message = agent.resolve_confirmation(True).message
    assert len(ws.snapshot().physical_pairs) == 7 and KEY not in message.content
    assert len(message.tool_calls) == 2 and all(c.succeeded for c in message.tool_calls)
    for i in range(8):
        agent.send_message(CONFIG, f"问题{i}")
    turns = llm.history[-1][0]
    assert len(turns) == 13 and turns[0]["content"] == "问题1"
    assert all(t["role"] in ("user", "assistant") for t in turns) and KEY not in repr(turns)


@pytest.mark.parametrize("cancel_picker", (False, True))
def test_rejection_locks_queued_and_new_calls(ws, cancel_picker):
    ws.accept = False
    llm = Script(AssistantTurn(tool_calls=(call("request_export", kind="DATA_XLSX"),
                                          call("request_switch_case", case_key=APPLE))),
                 AssistantTurn(tool_calls=(call("inspect_calibration", run_geometric=True), call("get_workspace_overview"))),
                 AssistantTurn("未更改"))
    agent = AgentOrchestrator(ws, llm)
    assert agent.send_message(CONFIG, "导出").confirmation
    result = agent.resolve_confirmation(cancel_picker)
    assert result.declined and ws.snapshot().active_case == CASE and not ws.snapshot().calibration
    assert [c.succeeded for c in result.message.tool_calls] == [False, False, False, True]
    assert all(len(schemas) == 7 for _, schemas in llm.history[1:])


def test_step_cap_cancellation_and_safe_summary(ws):
    llm = Script(AssistantTurn(tool_calls=(call("get_workspace_overview"), call("request_add_physical_pair", **PAIR))),
                 AssistantTurn("汇总", (call("request_add_physical_pair", **PAIR),)),
                 AssistantTurn(tool_calls=(call("request_export", kind="AGENT_MARKDOWN"),)),
                 OSError(KEY), CancelledError())
    agent = AgentOrchestrator(ws, llm)
    answer = agent.send_message(replace(CONFIG, max_tool_steps=1), "查").message
    assert not llm.history[-1][1] and "上限" in answer.content and not answer.tool_calls[-1].succeeded
    assert agent.send_message(CONFIG, "导出").confirmation
    agent.cancel_turn()
    with pytest.raises(ValueError):
        agent.resolve_confirmation(True)
    assert not ws.files
    failed = agent.send_message(CONFIG, "出错").message
    assert failed.error and KEY not in failed.error
    with pytest.raises(CancelledError):
        agent.send_message(CONFIG, "取消")
    summary = export_markdown_summary([ChatMessage("user", KEY), answer, failed,
                                       ChatMessage("assistant", "未完成", completed=False),
                                       ChatMessage("user", "尚未回答")], KEY)
    assert "汇总" in summary and KEY not in summary and "尚未回答" not in summary


def test_change_during_preview_and_two_sequential_confirmations(ws):
    llm = Script(AssistantTurn(tool_calls=(call("request_switch_case", case_key=APPLE),
                                          call("request_add_physical_pair", **PAIR))),
                 AssistantTurn("仅配对已保存"))
    agent = AgentOrchestrator(ws, llm)
    first = agent.send_message(CONFIG, "切换并记录")
    assert first.confirmation.tool_name == "request_switch_case"
    ws.commit(ws.snapshot(), active_case=OTHER)
    second = agent.resolve_confirmation(True)
    assert second.confirmation.tool_name == "request_add_physical_pair"
    result = agent.resolve_confirmation(True)
    assert [r.succeeded for r in result.message.tool_calls] == [False, True]
    assert ws.snapshot().active_case == OTHER and len(ws.snapshot().physical_pairs) == 7


def test_read_only_orchestrator_ignores_unadvertised_calls(ws):
    llm = Script(AssistantTurn(tool_calls=(call("inspect_calibration", run_geometric=True),
                                          call("request_switch_case", case_key=APPLE))),
                 AssistantTurn("无变更"))
    agent = AgentOrchestrator(ws, llm)
    old = ws.snapshot()
    result = agent.send_message(replace(CONFIG, read_only=True), "查看标定")
    assert ws.snapshot() is old and not any(c.succeeded for c in result.message.tool_calls)
    assert all(len(schemas) == 7 for _, schemas in llm.history)
