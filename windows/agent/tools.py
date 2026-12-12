"""Tool declarations are also the runtime allowlist, including nested objects."""

from copy import deepcopy
import json
import math
import sys
from uuid import uuid4

from core.contact_angle import DEMO_PRESETS, FIT_METHODS, POLARITIES
from core.formulation_db import ADJUVANT_CATEGORIES, BUILTIN_CASES, CROP_WETTABILITY_PROFILES
from .models import WireToolCall
from .workspace import AgentWorkspacePort
from .workspace_actions import prepare_action
from . import workspace_analysis as analysis


def _obj(properties, required=()):
    schema = dict(type="object", properties=properties)
    if required:
        schema["required"] = list(required)
    return schema


def _enum(items):
    return dict(type="string", enum=list(items))


def _number(low=0, high=None, integer=False):
    result = dict(type="integer" if integer else "number", minimum=low)
    if high is not None:
        result["maximum"] = high
    return result


def _spec(name, description, fields=None, required=()):
    return dict(name=name, description=description, parameters=_obj(fields or {}, required))


_TEXT = {"type": "string"}
_BOOL = {"type": "boolean"}
_NUM = _number()
_ID = _number(1, 2**53-1, True)
_CASE = _enum(BUILTIN_CASES)
_PAGE = dict(offset=_number(0, integer=True), limit=_number(1, 40, True))
_FILTERS = dict(crop=_enum(CROP_WETTABILITY_PROFILES), category=_enum(ADJUVANT_CATEGORIES),
                replace_key=_TEXT, keyword=_TEXT, max_eco_score=_number(0, 10), allow_silicone=_BOOL)
_FIT = _enum((*FIT_METHODS, *(v.upper() for v in FIT_METHODS)))
_PAIR = dict(surface=_TEXT, reference_angle_deg=_number(0, 180), leafdrop_angle_deg=_number(0, 180), notes=_TEXT)
_PARAMS = _obj({f["name"]: _TEXT if f["type"] == "categorical" else _NUM
                for case in BUILTIN_CASES.values() for f in case["feature_specs"]})
_GOALS = _obj({g: _NUM for case in BUILTIN_CASES.values() for g in (*case["all_objectives"], analysis.FIELD)})
_EDIT = _obj(dict(operation=_enum(["add", "update", "delete"]), run_id=_ID, params=_PARAMS, objectives=_GOALS,
                  clear_field_retention=_BOOL, note=dict(type="string", maxLength=300)), ["operation"])

_READ = (
    _spec("get_workspace_overview", "获取激活案例、配方字段和范围、拍测结果、数据来源及计算缓存。"),
    _spec("query_formulation_data", "跨案例筛选、排序、分页查记录，返回全库统计和 Pareto 编号。默认按接触角升序。",
          dict(_PAGE, case_key=_CASE, run_id=_ID, source=_TEXT, adjuvant_key=_TEXT, max_angle_deg=_number(0, 180),
               min_retention=_NUM, sort_by=_TEXT, descending=_BOOL)),
    _spec("search_green_adjuvants", "按作物、材料类别、关键词、生态分和替换对象推荐绿色助剂。", _FILTERS),
    _spec("inspect_calibration", "读取双层标定。run_geometric 为真时重算 15 组几何靶标。",
          dict(_PAGE, run_geometric=_BOOL, fit_method=_FIT)),
    _spec("analyze_formulations", "分案例统计全量均值、极值、最佳记录和来源。可按材料或来源分组。",
          dict(_PAGE, case_key=_CASE, group_by=_enum(["case", "material", "source"]))),
    _spec("inspect_measurement", "雾滴照片、覆盖率和亮斑分布必须用 section=spray。侧视测角用 summary、frames 或 contour。",
          dict(_PAGE, section=_enum(["summary", "frames", "contour", "spray"]))),
    _spec("read_analysis", "分页查当前分析缓存。materials 为完整材料台账，含高风险对照。",
          dict(_PAGE, section=_enum(["optimizer", "surface", "backtest", "curves", "traces", "ledger",
                                     "adjuvants", "materials"])), ["section"]),
)
_COMPUTE = (
    _spec("run_bayesian_optimization", "拟合当前配方数据，推荐下一批试验并更新寻优页。",
          dict(include_primary=_BOOL, include_eco_cost=_BOOL, acquisition=_enum(["ehvi_mc", "parego"]),
               batch_size=_number(1, 5, True), auto_exclude_high_risk=_BOOL, allow_silicone=_BOOL,
               manual_excluded=dict(type="array", items=_TEXT))),
    _spec("run_strategy_backtest", "在当前案例运行四策略序贯回测并更新结果。",
          dict(n_seeds=_number(1, 30, True), n_budget=_number(2, integer=True))),
    _spec("calculate_field_ledger", "估算田间等效减施，编号仅提取 field_retention_pct，或分别提供两项田间滞留率。",
          dict(baseline_run_id=_ID, optimized_run_id=_ID, area_mu=_NUM, sprays_per_year=_number(0, integer=True),
               baseline_ai_g_per_mu=_NUM, baseline_retention_pct=_number(0, 100), optimized_retention_pct=_number(0, 100),
               ai_price_cny_per_kg=_NUM, baseline_adjuvant_cost_per_mu=_NUM, optimized_adjuvant_cost_per_mu=_NUM)),
    _spec("set_adjuvant_filters", "更新助剂筛选，category=all 与 replace_key=none 清除相应筛选。",
          dict(_FILTERS, category=_enum((*ADJUVANT_CATEGORIES, "all")))),
    _spec("calculate_surface", "按两个不同的连续因子和已拟合的目标更新响应面。", dict(x=_TEXT, y=_TEXT, target=_TEXT),
          ["x", "y", "target"]),
)
_ACTIONS = (
    _spec("request_switch_case", "请求切换激活案例。", dict(case_key=_CASE), ["case_key"]),
    _spec("request_append_measurement", "请求追加当前拍测结果，须提供当前案例全部配方参数，主性能可选。",
          dict(params=_PARAMS, measured_retention=_NUM), ["params"]),
    _spec("request_add_physical_pair", "请求新增实体标定对照。", _PAIR,
          ["surface", "reference_angle_deg", "leafdrop_angle_deg"]),
    _spec("request_edit_trials", "整批增删改试验，新增须提供全部因子和实测目标，拍测写回另用追加工具。",
          dict(case_key=_CASE, changes=dict(type="array", items=_EDIT, minItems=1, maxItems=20)), ["case_key", "changes"]),
    _spec("request_reset_dataset", "请求丢弃自定义记录，恢复内置配方。", dict(case_key=_CASE), ["case_key"]),
    _spec("request_edit_physical_pair", "按从 1 开始的编号更新、删除实体对照或恢复全部示例。",
          dict(_PAIR, operation=_enum(["update", "delete", "reset"]), pair_id=_ID), ["operation"]),
    _spec("request_refit_measurement", "重新拟合当前图像或示例。基线偏移单位为 px 和度，俯角单位为度。",
          dict(demo=_enum(DEMO_PRESETS), fit_method=_FIT, polarity=_enum((*POLARITIES, *(p.upper() for p in POLARITIES))),
               baseline_y_px=_number(-30, 30), baseline_tilt_deg=_number(-10, 10), camera_pitch_deg=_number(-90, 90))),
    _spec("request_import", "由用户在系统对话框选择导入文件，不接受路径。",
          dict(kind=_enum(["IMAGE", "VIDEO", "CSV", "XLSX"]), case_key=_CASE), ["kind"]),
    _spec("request_export", "由用户在系统另存为对话框选择位置，不接受路径。",
          dict(kind=_enum(["ANNOTATED_PNG", "WETTING_HTML", "DATA_XLSX", "COMPREHENSIVE_XLSX",
                           "CALIBRATION_CSV", "AGENT_MARKDOWN"])), ["kind"]),
)
AGENT_TOOL_SPECS = _READ + _COMPUTE + _ACTIONS
READ_TOOLS = tuple(_spec("inspect_calibration", "只读查看已有标定结果和配对。", _PAGE)
                   if t["name"] == "inspect_calibration" else t for t in _READ)


def _validate(value, schema, path="参数"):
    kind = schema["type"]
    if kind == "object" and isinstance(value, dict):
        props = schema["properties"]
        if value.keys() - props.keys():
            raise ValueError(f"{path} 包含未知字段。")
        missing = set(schema.get("required", [])) - value.keys()
        if missing:
            raise ValueError(f"{path} 缺少字段 {', '.join(sorted(missing))}。")
        for key, item in value.items():
            _validate(item, props[key], key)
        return
    if kind == "array" and isinstance(value, list):
        if not schema.get("minItems", 0) <= len(value) <= schema.get("maxItems", math.inf):
            raise ValueError(f"{path} 一批须为 1–20 条。")
        for item in value:
            _validate(item, schema["items"], path)
        return
    if kind == "boolean" and type(value) is bool:
        return
    if kind == "string" and isinstance(value, str):
        if ((value.strip() or path in ("notes", "keyword")) and len(value) <= schema.get("maxLength", math.inf)
                and ("enum" not in schema or value in schema["enum"])):
            return
    if (kind == "integer" and type(value) is int) or (kind == "number" and type(value) in (float, int)):
        if schema["minimum"] <= value <= schema.get("maximum", sys.float_info.max):
            return
    raise ValueError(f"{path} 类型、取值或范围无效。")


def _object(pairs):
    if len(dict(pairs)) != len(pairs):
        raise ValueError("不允许重复字段。")
    return dict(pairs)


class AgentTools:
    def __init__(self, workspace: AgentWorkspacePort):
        self.port = workspace
        self._pending = None

    @staticmethod
    def schemas(read_only=False):
        return deepcopy(READ_TOOLS if read_only else AGENT_TOOL_SPECS)

    def execute(self, call, arguments=None, *, read_only=False):
        """Return a JSON-compatible result or pause with a PendingConfirmation."""
        if self._pending:
            raise RuntimeError("请先处理待确认的操作。")
        if isinstance(call, str):
            raw = json.dumps({} if arguments is None else arguments, allow_nan=False)
            call = WireToolCall(uuid4().hex, call, raw)
        name = call.name
        specs = READ_TOOLS if read_only else AGENT_TOOL_SPECS
        spec = next((t for t in specs if t["name"] == name), None)
        if not spec:
            raise ValueError("只读模式禁止变更或重算。" if read_only else "未识别工具。")
        args = json.loads(call.arguments_json, object_pairs_hook=_object)
        if read_only and name == "inspect_calibration" and isinstance(args, dict) and args.get("run_geometric"):
            raise ValueError("只读模式禁止重算几何标定。")
        _validate(args, spec["parameters"])
        if name == "inspect_measurement" and args.get("section") == "spray":
            reader = getattr(self.port, "spray_report", None)
            if not reader:
                raise ValueError("请先在拍测页打开照片。")
            return dict(status="ok", report=reader())
        state = self.port.snapshot()
        handlers = {"query_formulation_data": analysis.query, "search_green_adjuvants": analysis.search,
                    "analyze_formulations": analysis.analyze, "inspect_measurement": analysis.inspect_measurement,
                    "read_analysis": analysis.cached}
        if name.startswith("request_"):
            self._pending = prepare_action(self.port, state, call, args)
            return self._pending.confirmation
        if name == "get_workspace_overview":
            result = analysis.overview(state)
        elif name == "inspect_calibration":
            result = analysis.calibration(self.port, state, args)
        elif name in handlers:
            result = handlers[name](state, args)
        else:
            result = analysis.compute(self.port, state, name, args)
        return analysis.json_data(dict(status="ok", **result))

    def resolve_confirmation(self, approved: bool):
        if type(approved) is not bool or self._pending is None:
            raise ValueError("须对待确认操作明确同意或拒绝。")
        action, self._pending = self._pending, None
        if not approved:
            return dict(status="rejected_by_user", message="用户已拒绝，本轮不再发起变更。")
        return analysis.json_data({"status": "ok", **action.apply()})
