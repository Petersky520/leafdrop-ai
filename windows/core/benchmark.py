"""无泄露的序贯配方回测与等效叶面沉积减施测算。"""

from math import isfinite
from numbers import Integral, Real

import numpy as np
import pandas as pd
from sklearn.linear_model import Ridge
from sklearn.preprocessing import PolynomialFeatures, StandardScaler

from core.optimizer import FeatureSpace, MultiObjectiveBayesianOptimizer, compute_hypervolume, objective_scaling


STRATEGIES = ("LeafDrop MOBO", "RSM 响应面法", "OFAT 单因素轮换法", "Random 随机筛选")
STRATEGY_COLORS = ("#0F766E", "#4F46A5", "#B45309", "#64748B")


def _retention_column(frame, objectives):
    return next((column for column in ("retention_mg_cm2", "encapsulation_eff_pct") if column in frame),
                objectives[1])


def _desirability(predictions_min, observed_min):
    ideal, span = objective_scaling(observed_min)
    desirability = np.clip(1.1 - (predictions_min - ideal) / span, 1e-6, 1)
    return np.exp(np.log(desirability).mean(axis=1))


def _response_surface(observed_y, observed_x, candidate_x, nearest, factor_count):
    if len(observed_y) < max(5, factor_count + 1) or len(np.unique(observed_x, axis=0)) < 4:
        return int(np.argmax(nearest))
    scale = StandardScaler().fit(observed_x)
    quadratic = PolynomialFeatures(degree=2, include_bias=False)
    design = quadratic.fit_transform(scale.transform(observed_x))
    model = Ridge(alpha=1.0).fit(design, observed_y)
    predicted = model.predict(quadratic.transform(scale.transform(candidate_x)))
    return int(np.lexsort((-nearest, -_desirability(predicted, observed_y)))[0])


def _one_factor(observed_y, observed_x, candidates, start_axis, space):
    best = observed_x[np.argmax(_desirability(observed_y, observed_y))]
    differences = space.factor_differences(candidates, best)
    relaxed = []
    for offset in range(differences.shape[1]):
        axis = (start_axis + offset) % differences.shape[1]
        possible = np.flatnonzero(differences[:, axis] > 1e-12)
        if not len(possible):
            continue
        on_axis = differences[possible, axis]
        off_axis = differences[possible].sum(axis=1) - on_axis
        best_index = np.lexsort((on_axis, off_axis))[0]
        choice, deviation = int(possible[best_index]), float(off_axis[best_index])
        if deviation <= 1e-12:
            return choice
        relaxed.append((deviation, offset, choice))
    # When no exact one-factor neighbor exists, minimize changes to the other factors.
    return min(relaxed)[2] if relaxed else 0


def _numeric_frame(frame, label):
    try:
        values = frame.to_numpy(dtype=float)
    except (TypeError, ValueError, OverflowError) as error:
        raise ValueError(f"{label}必须为有限数值。") from error
    if not np.isfinite(values).all():
        raise ValueError(f"{label}必须为有限数值。")
    return values


def _trace(strategy, initial, budget, seed, features, targets, space, factor_codes, coordinates,
           feature_specs, objective_cols, maximize):
    rng = np.random.default_rng(seed)
    sign = np.where(maximize, -1, 1)
    selected = list(initial)
    remaining = np.ones(len(features), dtype=bool)
    remaining[initial] = False
    while len(selected) < budget:
        candidates = np.flatnonzero(remaining)
        if strategy == STRATEGIES[-1]:
            position = int(rng.integers(len(candidates)))
        elif strategy == STRATEGIES[0]:
            optimizer = MultiObjectiveBayesianOptimizer(
                feature_specs, objective_cols, maximize, random_state=int(rng.integers(2**31)),
            )
            observed = pd.concat((features.iloc[selected], targets.iloc[selected]), axis=1)
            position = optimizer.select_from_pool(observed, features.iloc[candidates])
        else:
            observed = _numeric_frame(targets.iloc[selected], "已观察回测目标") * sign
            if strategy == STRATEGIES[1]:
                nearest = space.distances(coordinates[candidates], coordinates[selected]).min(axis=1)
                position = _response_surface(observed, factor_codes[selected], factor_codes[candidates],
                                             nearest, coordinates.shape[1])
            else:
                position = _one_factor(observed, coordinates[selected], coordinates[candidates],
                                       len(selected) - len(initial), space)
        next_index = int(candidates[position])
        selected.append(next_index)
        remaining[next_index] = False
    return selected


def _relative_change(new, baseline, decrease=False):
    if baseline == 0:
        return 0.0 if new == 0 else None
    return 100 * (baseline - new if decrease else new - baseline) / baseline


def _summarize(traces, targets, angles, retention, steps, ref_point, target_volume):
    n_seeds = len(traces)
    metrics = ("hv", "min_angle", "best_retention")
    curves, summary = {}, {}
    for strategy in STRATEGIES:
        data = np.empty((n_seeds, len(steps), len(metrics)))
        for seed, strategies in traces.items():
            selection = strategies[strategy]
            for position, step in enumerate(steps):
                indices = selection[:step]
                data[seed, position] = (compute_hypervolume(targets[indices], ref_point),
                                        angles[indices].min(), retention[indices].max())
        means, deviations = data.mean(axis=0), data.std(axis=0)
        curve = {"step": steps}
        for index, metric in enumerate(metrics):
            curve[f"{metric}_mean"], curve[f"{metric}_std"] = means[:, index], deviations[:, index]
        curves[strategy] = pd.DataFrame(curve)
        reached = [steps[hits[0]] for values in data[:, :, 0]
                   if len(hits := np.flatnonzero(values >= target_volume - 1e-12))]
        capped = sum(reached) + (n_seeds - len(reached)) * (steps[-1] + 1)
        summary[strategy] = {
            "mean_rounds_to_target": float(np.mean(reached)) if reached else None,
            "reach_rate_pct": 100 * len(reached) / n_seeds,
            "censored_mean_rounds": capped / n_seeds,
            "final_hv_mean": float(means[-1, 0]), "final_min_angle_mean": float(means[-1, 1]),
            "final_best_retention_mean": float(means[-1, 2]),
        }
    baseline = summary[STRATEGIES[-1]]
    for stats in summary.values():
        stats["experiment_reduction_pct"] = _relative_change(
            stats["censored_mean_rounds"], baseline["censored_mean_rounds"], decrease=True,
        )
        stats["hypervolume_gain_pct"] = _relative_change(stats["final_hv_mean"], baseline["final_hv_mean"])
        stats["angle_reduction_pct"] = _relative_change(stats["final_min_angle_mean"], baseline["final_min_angle_mean"],
                                                        decrease=True)
    return curves, summary


def run_benchmark(
    df, feature_specs, objective_cols, maximize, n_init=4, n_budget=16, n_seeds=8, *,
    angle_col="contact_angle_deg", retention_col=None,
) -> dict:
    """用共同初始点进行无放回回测，选点结束后才按全池参照离线计分。"""
    if any(not isinstance(value, Integral) or isinstance(value, bool) for value in (n_init, n_budget, n_seeds)):
        raise ValueError("初始点数、试验预算和种子数必须为整数。")
    if not 2 <= n_init <= n_budget <= len(df) or n_seeds < 1:
        raise ValueError("需满足 2 ≤ 初始点数 ≤ 试验预算 ≤ 池大小，种子数至少为 1。")
    objective_cols, maximize = list(objective_cols), list(maximize)
    space = FeatureSpace(feature_specs)
    if (len(objective_cols) not in (2, 3) or len(set(objective_cols)) != len(objective_cols)
            or len(maximize) != len(objective_cols) or set(objective_cols).intersection(space.specs)):
        raise ValueError("回测需要两个或三个不同于制剂因子的优化目标及其方向。")
    if not df.columns.is_unique:
        raise ValueError("回测配方表含重复列。")
    retention_col = _retention_column(df, objective_cols) if retention_col is None else retention_col
    missing = set(space.specs).union(objective_cols, (angle_col, retention_col)).difference(df.columns)
    if missing:
        raise ValueError(f"回测数据缺失列：{', '.join(sorted(missing))}")
    features = df[list(space.specs)].reset_index(drop=True)
    targets = df[objective_cols].reset_index(drop=True)
    factor_codes, coordinates = space.encode(features), space.design_coordinates(features)

    traces, initial_indices = {}, {}
    for seed in range(n_seeds):
        initial = np.random.default_rng(seed).choice(len(df), size=n_init, replace=False).tolist()
        initial_indices[seed] = initial
        traces[seed] = {
            strategy: _trace(
                strategy, initial, n_budget, np.random.SeedSequence([seed, index, 2026]),
                features, targets, space, factor_codes, coordinates, feature_specs, objective_cols, maximize,
            )
            for index, strategy in enumerate(STRATEGIES)
        }

    values = _numeric_frame(targets, "全池回测目标") * np.where(maximize, -1, 1)
    angles, retention = _numeric_frame(df[[angle_col, retention_col]], "回测统计列").T
    ideal, scale = objective_scaling(values)
    normalized = (values - ideal) / scale
    ref_point = (1.1,) * len(objective_cols)
    full_volume = compute_hypervolume(normalized, ref_point)
    target_fraction = .90
    target_volume = target_fraction * full_volume
    steps = list(range(n_init, n_budget + 1))
    curves, summary = _summarize(traces, normalized, angles, retention, steps, ref_point, target_volume)
    return {
        "curves": curves, "summary": summary, "traces": traces, "initial_indices": initial_indices,
        "full_pool_hypervolume": full_volume, "target_hypervolume": target_volume,
        "target_fraction": target_fraction, "reference_point": ref_point, "objective_cols": objective_cols,
        "maximize": maximize, "angle_col": angle_col, "retention_col": retention_col,
        "n_init": n_init, "n_budget": n_budget, "n_seeds": n_seeds,
    }


def field_reduction_ledger(
    area_mu, sprays_per_year, baseline_ai_g_per_mu, baseline_retention_pct, optimized_retention_pct,
    ai_price_cny_per_kg, baseline_adjuvant_cost_per_mu=2.5, optimized_adjuvant_cost_per_mu=3.2,
) -> dict:
    """按等效叶面沉积核算有效成分用量、助剂差额和年度净收益。"""
    inputs = {
        "area_mu": area_mu, "sprays_per_year": sprays_per_year, "baseline_ai_g_per_mu": baseline_ai_g_per_mu,
        "baseline_retention_pct": baseline_retention_pct, "optimized_retention_pct": optimized_retention_pct,
        "ai_price_cny_per_kg": ai_price_cny_per_kg, "baseline_adjuvant_cost_per_mu": baseline_adjuvant_cost_per_mu,
        "optimized_adjuvant_cost_per_mu": optimized_adjuvant_cost_per_mu,
    }
    labels = ("种植面积", "每年施用次数", "基准有效成分用量", "基准滞留率", "优化后滞留率",
              "有效成分单价", "基准助剂成本", "优化后助剂成本")
    for name, value, label in zip(inputs, inputs.values(), labels):
        if isinstance(value, bool) or not isinstance(value, Real) or not isfinite(value) or value < 0:
            raise ValueError(f"{label}须为非负有限数值。")
        inputs[name] = float(value)
    if area_mu <= 0 or not isinstance(sprays_per_year, Integral):
        raise ValueError("种植面积须大于 0，每年施用次数须为非负整数。")
    if not (0 < baseline_retention_pct <= 100 and 0 < optimized_retention_pct <= 100):
        raise ValueError("两种配方的滞留率均须大于 0% 且不超过 100%。")
    inputs["sprays_per_year"] = int(sprays_per_year)

    retention_ratio = inputs["baseline_retention_pct"] / inputs["optimized_retention_pct"]
    reduction_ratio = 1 - retention_ratio
    baseline_annual = inputs["baseline_ai_g_per_mu"] * sprays_per_year
    optimized_ai = inputs["baseline_ai_g_per_mu"] * retention_ratio
    annual_saved = baseline_annual * reduction_ratio
    ai_savings = annual_saved / 1000 * inputs["ai_price_cny_per_kg"]
    adjuvant_delta = (inputs["optimized_adjuvant_cost_per_mu"] - inputs["baseline_adjuvant_cost_per_mu"]) * sprays_per_year
    net = ai_savings - adjuvant_delta
    results = {
        "retention_ratio": retention_ratio, "reduction_ratio": reduction_ratio,
        "reduction_ratio_pct": 100 * reduction_ratio, "baseline_annual_ai_g_per_mu": baseline_annual,
        "optimized_ai_g_per_mu": optimized_ai, "annual_ai_saved_g_per_mu": annual_saved,
        "annual_ai_saved_total_kg": annual_saved * area_mu / 1000, "ai_cost_saved_cny_per_mu": ai_savings,
        "adjuvant_delta_cny_per_mu": adjuvant_delta, "net_savings_cny_per_mu": net,
        "total_annual_net_savings_wan": net * area_mu / 10000,
        "annual_env_loss_reduction_kg_per_10k_mu": annual_saved * 10,
    }
    if not all(isfinite(value) for value in results.values()):
        raise ValueError("输入数值超出账本的可计算范围。")
    assumptions = (
        "按相同的叶面有效沉积目标 D = 用量 × 滞留率折算。"
        "优化用量等于基准用量乘以基准滞留率与优化滞留率之比。"
        "在目标沉积相同且施用量守恒时，减施量等于未滞留量的减少，"
        "据此估算可能流入土壤或水体的有效成分减量。"
    )
    return {**inputs, **results, "assumptions": assumptions}
