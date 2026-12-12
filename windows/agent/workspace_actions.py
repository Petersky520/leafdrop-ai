"""Validate proposed operations without mutating a published workspace."""

from dataclasses import dataclass
from hashlib import sha256
import json
from typing import Callable
from uuid import uuid4

import numpy as np
import pandas as pd

from core.contact_angle import DEMO_PRESETS, analyze_image_sequence, generate_demo_droplet, measure_contact_angle
from core.formulation_db import (
    _canonical_category, _validate_range, append_measured_sample, load_builtin_dataset, validate_field_retention,
)
from .models import PendingActionType, PendingConfirmation
from .workspace import example_pairs
from .workspace_analysis import ANGLE, FIELD, measurement_fields, pair_statistics


@dataclass(frozen=True)
class PreparedAction:
    confirmation: PendingConfirmation
    apply: Callable[[], dict]


def _baseline(state):
    # Published states are replaced, never mutated. Also catch in-place edits of
    # shared DataFrames, arrays and nested measurement dictionaries.
    def digest(value):
        if isinstance(value, pd.DataFrame):
            return tuple(value.columns), sha256(pd.util.hash_pandas_object(value).values.tobytes()).digest()
        if isinstance(value, np.ndarray):
            return value.shape, sha256(value.tobytes()).digest()
        if isinstance(value, dict):
            return tuple((k, digest(v)) for k, v in value.items())
        if isinstance(value, (tuple, list)):
            return tuple(map(digest, value))
        return repr(value)
    return digest({k: v for k, v in vars(state).items() if k != "model"})


def _dataset_changes(state, key, frame, meta, reset=False):
    datasets = dict(state.datasets)
    datasets[key] = frame, dict(meta, n_runs=len(frame))
    custom = state.custom_cases - {key} if reset else state.custom_cases | {key}
    changes = dict(datasets=datasets, custom_cases=custom)
    if key == state.active_case:
        changes.update(optimizer=None, model=None, surface=None, backtest=None, ledger=None)
    return changes


def _edit_trials(frame, meta, changes, top_down):
    rows = {r["run_id"]: r for r in frame.to_dict("records")}
    next_id = max(rows, default=0) + 1
    affected, preview = [], []
    for change in changes:
        operation = change["operation"]
        adding = operation == "add"
        if adding == ("run_id" in change):
            raise ValueError("新增自动编号，修改和删除须指定试验编号。")
        run = next_id if adding else change["run_id"]
        if run in affected or (not adding and run not in rows) or run >= 2**53:
            raise ValueError(f"试验 #{run} 不存在、重复或编号无效。")
        affected.append(run)
        if adding:
            next_id += 1
        if operation == "delete":
            if set(change) != {"operation", "run_id"}:
                raise ValueError("删除只接受试验编号。")
            old = rows.pop(run)
            preview.append(f"删除 #{run} · {old[meta['categorical_col']]} · {old[ANGLE]}° · {old['measurement_source']}")
            continue
        params, goals = change.get("params", {}), change.get("objectives", {})
        if set(params) - set(meta["feature_cols"]) or set(goals) - {*meta["all_objectives"], FIELD}:
            raise ValueError("包含当前案例以外的字段。")
        if top_down and ANGLE in goals:
            raise ValueError("当前为顶视图，禁止写入接触角。")
        old = rows.get(run, {})
        row = dict(old, run_id=run)
        for spec in meta["feature_specs"]:
            name = spec["name"]
            if name not in params:
                if adding:
                    raise ValueError(f"缺少配方参数 {name}。")
                continue
            value = params[name]
            if spec["type"] == "categorical":
                value = _canonical_category(value)
                if value not in spec["choices"]:
                    raise ValueError("材料不在当前设计范围。")
            elif not spec["low"] <= value <= spec["high"]:
                raise ValueError(f"{name} 超出当前设计范围。")
            row[name] = value
        for k, v in goals.items():
            if k == FIELD:
                validate_field_retention(v)
            else:
                _validate_range(v, k, meta["field_labels"][k])
            row[k] = v
        if set(meta["all_objectives"]) - row.keys():
            raise ValueError("新增试验须提供全部实测目标。")
        if change.get("clear_field_retention"):
            if FIELD in goals or pd.isna(old.get(FIELD)):
                raise ValueError("无法同时设置和清除，或该行没有田间滞留率。")
            row[FIELD] = None
        diffs = []
        for k in (*meta["feature_cols"], *meta["all_objectives"], FIELD):
            before, after = old.get(k), row.get(k)
            if (pd.isna(before) and pd.isna(after)) or before == after:
                continue
            diffs.append(f"{meta['field_labels'][k]} {'空' if pd.isna(before) else before} → "
                         f"{'清除' if pd.isna(after) else after}")
        note = change.get("note", "").strip()
        if note:
            diffs.append(f"备注 {note}")
        if not diffs:
            raise ValueError(f"试验 #{run} 没有变化。")
        source = "手工录入（AI 协助）" if adding else f"{old['measurement_source']} · 手工修订（AI 协助）"
        row["measurement_source"] = source + (f" · {note}" if note else "")
        rows[run] = row
        preview.append(f"{'新增' if adding else '修改'} #{run} · " + "，".join(diffs))
    if not rows:
        raise ValueError("至少须保留一条试验。")
    updated = pd.DataFrame(list(rows.values()))
    updated.attrs = frame.attrs.copy()
    return updated, affected, "\n".join(preview)


def _pair_description(pair):
    return (f"{pair['surface']} · 商用仪器 {pair['reference_angle_deg']:g}° · "
            f"LeafDrop {pair['leafdrop_angle_deg']:g}° {pair.get('notes', '')}").strip()


def _pairs(state, args, adding):
    pairs = list(state.physical_pairs)
    operation = "add" if adding else args["operation"]
    fields = {k: v.strip() if isinstance(v, str) else v for k, v in args.items() if k not in ("operation", "pair_id")}
    for key in ("reference_angle_deg", "leafdrop_angle_deg"):
        if key in fields and not 0 < fields[key] < 180:
            raise ValueError("实体对照接触角须大于 0 且小于 180。")
    if adding:
        pairs.append({"notes": "", **fields})
        preview = f"新增 #{len(pairs)} · {_pair_description(fields)}"
    elif operation == "reset":
        if len(args) != 1:
            raise ValueError("恢复示例不接受其他字段。")
        pairs = list(example_pairs())
        preview = f"将全部 {len(state.physical_pairs)} 条配对替换为 {len(pairs)} 条内置示例。"
    else:
        index = args.get("pair_id", 0) - 1
        if not 0 <= index < len(pairs):
            raise ValueError("配对编号不存在。")
        old = pairs[index]
        if operation == "delete":
            if fields:
                raise ValueError("删除只接受配对编号。")
            pairs.pop(index)
            preview = f"删除 #{index+1} · {_pair_description(old)}"
        else:
            pairs[index] = {**old, **fields}
            preview = f"修改 #{index+1} · {_pair_description(old)} → {_pair_description(pairs[index])}"
    if tuple(pairs) == state.physical_pairs:
        raise ValueError("标定记录没有变化。")
    return tuple(pairs), preview


def _refit(port, state, demo, settings):
    sequence = None
    if demo:
        source = generate_demo_droplet(demo)
        if "frames" in source:
            sequence = analyze_image_sequence(source["frames"], timestamps_s=source["timestamps_s"], **settings)
            image = source["frames"][-1]
        else:
            image = source["image_bgr"]
    else:
        image = state.measurement["original_bgr"]
    measured = measure_contact_angle(image, **settings)
    port.commit(state, measurement=measured, sequence=sequence, fit_settings=settings)
    return dict(measurement=measurement_fields(measured), frame_count=len(sequence["frames"]) if sequence else 1)


def prepare_action(port, state, call, args):
    name = call.name
    key = args.get("case_key", state.active_case)
    frame, meta = state.datasets[key]
    baseline = _baseline(state)
    changes = {}
    result = dict(case_key=key)
    deferred = None
    if name == "request_switch_case":
        if key == state.active_case:
            raise ValueError("当前已激活该案例。")
        title = "切换配方案例"
        summary = f"从「{state.dataset[1]['title']}」切换到「{meta['title']}」，清除原案例分析缓存。"
        changes = dict(active_case=key, optimizer=None, model=None, surface=None, backtest=None, ledger=None)
        result["sample_count"] = len(frame)
    elif name == "request_append_measurement":
        m = state.measurement
        if not m or state.top_down or not m.get("can_append_angle", True):
            raise ValueError("请先完成侧视拍测，顶视铺展参考不能写回接触角。")
        if set(args["params"]) != set(meta["feature_cols"]):
            raise ValueError("请提供当前案例全部配方参数且不要添加其他字段。")
        updated = append_measured_sample(frame, meta, args["params"], m["theta_avg"],
                                         args.get("measured_retention"), perspective_mode=m.get("perspective_mode"))
        changes = _dataset_changes(state, key, updated, meta)
        row = updated.iloc[-1]
        title = "追加拍测结果"
        labels = meta["field_labels"]
        params = "、".join(f"{labels[k]} {row[k]}" for k in meta["feature_cols"])
        primary = meta["primary_retention_col"]
        summary = (f"{meta['title']} · #{row.run_id} · {m['theta_avg']:.2f}°\n{params}\n"
                   f"{labels[primary]} {row[primary]:.4g} · {row.measurement_source}")
        result.update(run_id=int(row.run_id), sample_count=len(updated))
    elif name in ("request_edit_trials", "request_reset_dataset"):
        reset = name == "request_reset_dataset"
        if reset:
            if key not in state.custom_cases:
                raise ValueError("此案例已是内置示例。")
            updated, meta = load_builtin_dataset(key)
            title, preview = "恢复内置配方表", "将丢弃全部自定义数据，无法撤销。"
        else:
            updated, affected, preview = _edit_trials(frame, meta, args["changes"], state.top_down)
            title = f"修改配方表 · {len(affected)} 条"
            result.update(affected_ids=affected)
        summary = f"{meta['title']} · {len(frame)} → {len(updated)} 组\n{preview}"
        changes = _dataset_changes(state, key, updated, meta, reset)
        result["sample_count"] = len(updated)
    elif name in ("request_add_physical_pair", "request_edit_physical_pair"):
        adding = name == "request_add_physical_pair"
        title = "新增实体标定对照" if adding else "修改实体标定对照"
        pairs, summary = _pairs(state, args, adding)
        changes = dict(physical_pairs=pairs)
        result.update(physical_statistics=pair_statistics(pairs))
    elif name == "request_refit_measurement":
        title = "重新拟合拍测"
        demo = args.get("demo")
        if not demo and (state.measurement or {}).get("original_bgr") is None:
            raise ValueError("请先提供图像或选择示例。")
        settings = dict(method="ellipse", polarity="backlight_dark_drop",
                        baseline_y_offset_px=0.0, baseline_tilt_offset_deg=0.0)
        if not demo:
            settings.update(state.fit_settings)
        aliases = {"fit_method": "method", "baseline_y_px": "baseline_y_offset_px",
                   "baseline_tilt_deg": "baseline_tilt_offset_deg"}
        for k, v in args.items():
            if k != "demo":
                settings[aliases.get(k, k)] = v.lower() if isinstance(v, str) else v
        source = DEMO_PRESETS[demo]["title"] if demo else "当前图像"
        pitch = settings.get("camera_pitch_deg")
        angle = "自动" if pitch is None else f"{pitch:g}°"
        summary = (f"{source} · {settings['method']} · {settings['polarity']}\n"
                   f"基线偏移 {settings['baseline_y_offset_px']:g} px、{settings['baseline_tilt_offset_deg']:g}° · 俯角 {angle}")

        def deferred():
            return _refit(port, state, demo, settings)
    elif name in ("request_import", "request_export"):
        importing = name == "request_import"
        kind = args["kind"]
        if key != state.active_case:
            raise ValueError("请先切换至导入目标案例。")
        if kind in ("ANNOTATED_PNG", "WETTING_HTML") and not state.measurement:
            raise ValueError("请先拍测。")
        title = ("导入 " if importing else "另存为 ") + kind
        summary = f"{meta['title']} · 确认后由您在系统对话框选择文件。"
        if importing:
            summary += f"将覆盖现有 {len(frame)} 条试验。" if kind in ("CSV", "XLSX") else "将替换当前拍测。"

        def deferred():
            done = port.import_file(state, kind, key) if importing else port.save_export(state, kind)
            if not done:
                return dict(status="rejected_by_user", message="用户取消了文件选择。")
            return dict(kind=kind, case_key=key)
    else:
        raise ValueError("未识别确认操作。")

    def apply():
        current = port.snapshot()
        if current is not state or _baseline(current) != baseline:
            raise ValueError("工作区已变化，请重新确认。")
        if deferred:
            return deferred()
        port.commit(state, **changes)
        return result

    action = name.removeprefix("request_").upper()
    kind_enum = PendingActionType("REFIT" if action == "REFIT_MEASUREMENT" else action)
    confirmation = PendingConfirmation(uuid4().hex, call.id, name, kind_enum, title, summary,
                                       json.dumps(args, ensure_ascii=False))
    return PreparedAction(confirmation, apply)
