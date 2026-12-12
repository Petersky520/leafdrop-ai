"""Local aggregate queries, paged views and explicit analysis runs."""

import math

import numpy as np
import pandas as pd

from core.benchmark import field_reduction_ledger, run_benchmark
from core.contact_angle import run_benchmark_calibration
from core.formulation_db import (
    ADJUVANT_DB, CROP_WETTABILITY_PROFILES, DATA_DISCLAIMER, get_adjuvant, is_high_risk_adjuvant,
    recommend_green_adjuvants, validate_field_retention,
)
from core.optimizer import MultiObjectiveBayesianOptimizer, compute_pareto_mask
from .workspace import example_pairs


FIELD = "field_retention_pct"
ANGLE = "contact_angle_deg"


def json_data(value):
    """Convert explicitly selected local results to strict JSON values."""
    if isinstance(value, np.generic):
        value = value.item()
    if isinstance(value, dict):
        return {str(k): json_data(v) for k, v in value.items()}
    if isinstance(value, (list, tuple)):
        return [json_data(v) for v in value]
    if value is pd.NA or (isinstance(value, float) and not math.isfinite(value)):
        return None
    if value is not None and not isinstance(value, (str, int, float, bool)):
        raise ValueError("分析结果含不可传输的字段。")
    return value


def page(rows, args, default=10, key="rows"):
    offset, limit = args.get("offset", 0), args.get("limit", default)
    end = offset + limit
    return {key: rows[offset:end], "count": len(rows), "next_offset": end if end < len(rows) else None}


def measurement_fields(m):
    if m is None:
        return None
    keys = ["frame_index", "t_s", "perspective_mode", "estimated_pitch_deg", "warnings", "method", "polarity",
            "baseline_method_note", "baseline_confidence", "orientation_correction_deg", "wetting_grade",
            "drop_height_px", "base_width_px", "aspect_ratio", "can_append_angle"]
    if m.get("perspective_mode") != "TOP_DOWN_FALLBACK":
        keys += ["theta_avg", "theta_asymmetry", "theta_left", "theta_right", "theta_circle", "theta_height_width",
                 "theta_ellipse_left", "theta_ellipse_right", "theta_ellipse_avg", "theta_poly_left",
                 "theta_poly_right", "theta_poly_avg", "baseline_y_px", "baseline_tilt_deg", "apparent_theta_avg",
                 "left_contact_px", "right_contact_px", "left_tangent", "right_tangent", "spreading_factor"]
    return {k: m[k] for k in keys if k in m}


def inspect_measurement(state, args):
    m = state.measurement
    if not m:
        raise ValueError("当前没有拍测结果。")
    seq = state.sequence or {}
    section = args.get("section", "summary")
    frames = seq.get("frames", pd.DataFrame())
    points = m.get("contour_points", [])
    if section == "contour":
        result = page(points, args, key="xy_px")
        result["xy_px"] = [list(p) for p in result["xy_px"]]
    elif section == "frames":
        result = page(frames, args)
        result["rows"] = [measurement_fields(r) for r in result["rows"].to_dict("records")]
    else:
        result = dict(measurement=measurement_fields(m), contour_count=len(points), frame_count=len(frames))
        if not state.top_down:
            result["dynamic"] = {k: seq[k] for k in ("theta_0_deg", "theta_inf_deg", "delta_theta_30s",
                                                     "delta_theta_30s_source", "k_decay_s_inv") if k in seq}
    return dict(result, section=section, perspective_mode=m.get("perspective_mode"), has_top_down_fallback=state.top_down)


def overview(state):
    frame, meta = state.dataset
    return dict(case_key=state.active_case, case_title=meta["title"], sample_count=len(frame),
                cases=[dict(case_key=k, title=m["title"], sample_count=len(df), custom=k in state.custom_cases)
                       for k, (df, m) in state.datasets.items()],
                field_labels=meta["field_labels"], feature_specs=meta["feature_specs"],
                objectives=meta["all_objectives"], primary_retention_col=meta["primary_retention_col"],
                measurement=measurement_fields(state.measurement), has_top_down_fallback=state.top_down,
                cached={k: getattr(state, k) is not None
                        for k in ("optimizer", "surface", "backtest", "ledger", "calibration", "adjuvants")},
                physical_pair_count=len(state.physical_pairs), data_disclaimer=DATA_DISCLAIMER,
                current_source=meta["data_disclaimer"])


def _stats(frame, meta):
    result = {}
    for k in (*meta["all_objectives"], FIELD):
        values = frame[k].dropna() if k in frame else []
        result[k] = (dict(n=len(values), min=values.min(), max=values.max(), median=values.median(),
                          mean=values.mean()) if len(values) else None)
    return result


def _sample(row, meta):
    return dict(run_id=row["run_id"], params={k: row[k] for k in meta["feature_cols"]},
                objectives={k: row[k] for k in (*meta["all_objectives"], FIELD) if k in row and pd.notna(row[k])},
                source=row["measurement_source"])


def query(state, args):
    frame, meta = state.datasets[args.get("case_key", state.active_case)]
    primary, category = meta["primary_retention_col"], meta["categorical_col"]
    order = args.get("sort_by", ANGLE)
    if order not in ("run_id", *meta["all_objectives"], FIELD) or order not in frame:
        raise ValueError("排序字段须为试验编号或当前案例的目标列。")
    mask = (frame[ANGLE] <= args.get("max_angle_deg", 180)) & (frame[primary] >= args.get("min_retention", 0))
    if "run_id" in args:
        mask &= frame.run_id == args["run_id"]
    if source := args.get("source"):
        mask &= frame.measurement_source.str.contains(source, case=False, regex=False, na=False)
    if material := args.get("adjuvant_key"):
        key = (get_adjuvant(material) or {}).get("key", material)
        mask &= frame[category].str.casefold() == key.casefold()
    matched = frame[mask].sort_values([order, "run_id"], ascending=[not args.get("descending"), True])
    result = page(matched, args, 5)
    result["rows"] = [_sample(row, meta) for row in result["rows"].to_dict("records")]
    goals = list(meta["objective_cols"])
    pareto = compute_pareto_mask(frame[goals].to_numpy(), meta["maximize"])
    high = frame[category].map(is_high_risk_adjuvant)
    green = ~high & frame[category].map(lambda k: get_adjuvant(k) is not None)
    return dict(result, case_key=meta["key"], field_labels=meta["field_labels"], primary_retention_col=primary,
                total_count=len(frame), matched_count=len(matched), matched_stats=_stats(matched, meta),
                objective_stats=_stats(frame, meta), pareto_objectives=goals, data_disclaimer=meta["data_disclaimer"],
                pareto_run_ids=frame.run_id[pareto].tolist(), best_wetting=_sample(frame.loc[frame[ANGLE].idxmin()], meta),
                best_primary_performance=_sample(frame.loc[frame[primary].idxmax()], meta),
                high_risk_controls=dict(count=high.sum(), objective_stats=_stats(frame[high], meta)),
                green_formulations=dict(count=green.sum(), objective_stats=_stats(frame[green], meta)),
                unclassified_count=(~(green | high)).sum())


def analyze(state, args):
    group = args.get("group_by", "case")
    keys = state.datasets if group == "case" and "case_key" not in args else [args.get("case_key", state.active_case)]
    results = []
    for key in keys:
        frame, meta = state.datasets[key]
        primary = meta["primary_retention_col"]
        col = meta["categorical_col"] if group == "material" else "measurement_source"
        grouped = [(key, frame)] if group == "case" else frame.groupby(col, sort=False, dropna=False)
        for label, df in grouped:
            wet, best = df.loc[df[ANGLE].idxmin()], df.loc[df[primary].idxmax()]
            results.append(dict(case_key=key, group=label, count=len(df), primary=primary, units=meta["field_labels"],
                                stats=_stats(df, meta), best_wetting_id=wet.run_id, best_primary_id=best.run_id,
                                best_wetting_source=wet.measurement_source, best_primary_source=best.measurement_source,
                                sources=df.measurement_source.value_counts(dropna=False).to_dict()))
    return page(results, args, key="groups")


def search(state, args):
    crop = args.get("crop", {"apple_leaf_microcapsule": "apple_cab_hydrophobic",
                            "botanical_ew_formulation": "general_foliar"}.get(state.active_case, "wheat_wax"))
    category, replace = args.get("category"), args.get("replace_key")
    eco, silicone = args.get("max_eco_score", 4.5), args.get("allow_silicone", True)
    ranked = recommend_green_adjuvants(crop, eco, silicone, category, replace, len(ADJUVANT_DB))
    word = args.get("keyword", "").strip().casefold()
    alias = (get_adjuvant(word) or {}).get("key")

    def matches(record):
        return alias == record["key"] or any(word in str(v).casefold() for v in record.values())

    profiles = {k: v for k, v in CROP_WETTABILITY_PROFILES.items() if word in f"{k} {v['name']}".casefold()}
    records = [r for r in ADJUVANT_DB.values() if word and matches(r) and r["eco_score"] <= eco
               and (not category or r["category"] == category) and (silicone or r["key"] != "trisiloxane_silwet")]
    return dict(crop=crop, crop_profiles=profiles, replaces=get_adjuvant(replace), matches=records,
                recommendations=[r for r in ranked if crop in profiles or matches(r)][:15 if word else 6])


def pair_statistics(pairs):
    if not pairs:
        return {"count": 0}
    x, y = np.array([(p["reference_angle_deg"], p["leafdrop_angle_deg"]) for p in pairs]).T
    error = y - x
    return dict(count=len(pairs), mae_deg=np.abs(error).mean(), rmse_deg=np.sqrt(np.mean(error**2)),
                max_error_deg=np.abs(error).max(), bias_deg=error.mean(),
                correlation=np.corrcoef(x, y)[0, 1] if np.ptp(x) and np.ptp(y) else None)


def calibration(port, state, args):
    geometric = state.calibration
    if args.get("run_geometric"):
        method = args.get("fit_method", "ellipse").lower()
        measured = run_benchmark_calibration(method=method)
        geometric = dict(measured, fit_method=method)
        port.commit(state, calibration=geometric)
    pairs = state.physical_pairs
    result = page(pairs, args, key="physical_pairs")
    result["physical_pairs"] = [dict(p, pair_id=i) for i, p in enumerate(result["physical_pairs"], args.get("offset", 0)+1)]
    return dict(result, physical_statistics=pair_statistics(pairs), example_count=sum(p in example_pairs() for p in pairs),
                geometric={k: v for k, v in geometric.items() if k != "records_df"} if geometric else None)


def cached(state, args):
    section = args["section"]
    report = state.backtest
    if section == "materials":
        result = page(list(ADJUVANT_DB.values()), args, key="materials")
    elif section in ("traces", "curves", "backtest"):
        if not report:
            raise ValueError("请先运行回测。")
        if section == "curves":
            rows = [dict(r, strategy=k) for k, df in report["curves"].items() for r in df.to_dict("records")]
            result = page(rows, args)
        elif section == "traces":
            ids = state.dataset[0].run_id.tolist()
            rows = [dict(seed=seed, initial_ids=[ids[i] for i in report["initial_indices"][seed]],
                         run_ids={k: [ids[i] for i in indices] for k, indices in paths.items()})
                    for seed, paths in report["traces"].items()]
            result = page(rows, args)
        else:
            result = {k: v for k, v in report.items() if k not in ("curves", "traces", "initial_indices")}
    else:
        data = getattr(state, section)
        if not data:
            raise ValueError("当前没有该项分析缓存。")
        result = dict(data)
        key = {"surface": "points", "optimizer": "pareto_run_ids", "adjuvants": "recommendations"}.get(section)
        if key:
            result.update(page(data[key], args, key=key))
    return dict(result, case_key=state.active_case, section=section)


def optimize(port, state, args):
    df, meta = state.dataset
    targets = [ANGLE]
    if args.get("include_primary", True):
        targets.append(meta["primary_retention_col"])
    if args.get("include_eco_cost", True):
        targets.append("eco_cost_index")
    if len(targets) < 2:
        raise ValueError("请在接触角之外再选一个目标。")
    acquisition = args.get("acquisition", "ehvi_mc")
    model = MultiObjectiveBayesianOptimizer(meta["feature_specs"], targets,
                                           [meta["objective_directions"][k] for k in targets], acquisition)
    options = dict(auto_exclude_high_risk=True, allow_silicone=True, manual_excluded=[])
    for k in options:
        options[k] = args.get(k, (state.optimizer or {}).get("options", {}).get(k, options[k]))
    excluded = {(get_adjuvant(k) or {}).get("key", k) for k in options["manual_excluded"]}
    choices = [k for k in meta["feature_specs"][0]["choices"]
               if k not in excluded and (get_adjuvant(k) or {}).get("category") not in excluded
               and (options["allow_silicone"] or k != "trisiloxane_silwet")
               and not (options["auto_exclude_high_risk"] and is_high_risk_adjuvant(k))]
    result = model.suggest(df, args.get("batch_size", 3), allowed_choices={meta["categorical_col"]: choices})
    ids = df.run_id[result.pop("pareto_mask")].tolist()
    result.update(targets=targets, acquisition=acquisition, options=options, pareto_run_ids=ids)
    port.commit(state, model=model, optimizer=result, surface=None)
    return result


def ledger(port, state, args):
    params = dict(area_mu=10000, sprays_per_year=4, baseline_ai_g_per_mu=30, ai_price_cny_per_kg=120)
    params.update(args)
    df = state.dataset[0]
    for prefix in ("baseline", "optimized"):
        run = params.pop(prefix + "_run_id", None)
        key = prefix + "_retention_pct"
        if run is not None:
            row = df[df.run_id == run]
            if row.empty:
                raise ValueError(f"当前案例没有试验 #{run}。")
            if key not in params and FIELD in row:
                params[key] = row[FIELD].iat[0]
        if validate_field_retention(params.get(key)) is None:
            raise ValueError("请提供基准和优化的田间滞留率，不能用滞留量或包封率替代。")
    result = dict(field_reduction_ledger(**params), inputs=params, baseline_run_id=args.get("baseline_run_id"),
                  optimized_run_id=args.get("optimized_run_id"))
    port.commit(state, ledger=result)
    return result


def compute(port, state, name, args):
    if name == "run_bayesian_optimization":
        return optimize(port, state, args)
    if name == "calculate_field_ledger":
        return ledger(port, state, args)
    if name == "run_strategy_backtest":
        df, meta = state.dataset
        budget = args.get("n_budget", min(16, len(df)))
        report = run_benchmark(df, meta["feature_specs"], meta["objective_cols"], meta["maximize"],
                               n_init=min(4, budget), n_budget=budget, n_seeds=args.get("n_seeds", 8))
        port.commit(state, backtest=report)
        return dict(summary=report["summary"], n_seeds=report["n_seeds"], n_budget=budget)
    if name == "set_adjuvant_filters":
        filters = {**(state.adjuvants or {}).get("filters", {}), **args}
        for key, clear in (("category", "all"), ("replace_key", "none")):
            if filters.get(key) == clear:
                del filters[key]
        if "replace_key" in filters and not is_high_risk_adjuvant(filters["replace_key"]):
            raise ValueError("替换对象须为高风险对照。")
        result = dict(search(state, filters), filters=filters)
        port.commit(state, adjuvants=result)
        return result
    if name == "calculate_surface":
        if state.model is None:
            raise ValueError("请先拟合优化模型。")
        x, y, z = state.model.predict_surface(args["x"], args["y"], {}, args["target"])
        points = np.column_stack((x.ravel(), y.ravel(), z.ravel())).tolist()
        result = dict(args, minimum=points[z.argmin()], maximum=points[z.argmax()], grid_size=len(z))
        port.commit(state, surface=dict(result, points=points))
        return result
    raise ValueError("未识别计算工具。")
