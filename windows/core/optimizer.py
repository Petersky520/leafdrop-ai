"""在连续与分类制剂因子上进行多目标高斯过程贝叶斯优化。"""

from hashlib import blake2b
from itertools import product
from math import prod
from numbers import Integral
from threading import RLock
import warnings

import numpy as np
import pandas as pd
from scipy.linalg import solve_triangular
from scipy.optimize import minimize
from scipy.spatial.distance import cdist
from scipy.stats import norm, qmc
from sklearn.exceptions import ConvergenceWarning
from sklearn.gaussian_process import GaussianProcessRegressor
from sklearn.gaussian_process.kernels import ConstantKernel, Matern, WhiteKernel
from sklearn.preprocessing import StandardScaler
from threadpoolctl import threadpool_limits

from core.formulation_db import ADJUVANT_DESCRIPTORS, get_adjuvant


def _numeric(values, label):
    try:
        points = np.asarray(values, dtype=float)
    except (TypeError, ValueError, OverflowError) as error:
        raise ValueError(f"{label}必须为有限数值。") from error
    if not np.isfinite(points).all():
        raise ValueError(f"{label}必须为有限数值。")
    return points


def compute_pareto_mask(objectives: np.ndarray, maximize: list[bool]) -> np.ndarray:
    """返回未被严格支配的行掩码，保留并列的非支配点。"""
    points = _numeric(objectives, "Pareto 目标")
    directions = np.asarray(maximize, dtype=bool)
    if points.ndim != 2 or directions.shape != (points.shape[1],) or not len(directions):
        raise ValueError("目标矩阵列数必须与优化方向数量一致。")
    points = points * np.where(directions, -1, 1)
    return np.array([
        not np.any(np.all(points <= row, axis=1) & np.any(points < row, axis=1))
        for row in points
    ], dtype=bool)


def _hypervolume_inputs(points_min, ref_point, dimensions):
    points = _numeric(points_min, "超体积目标")
    reference = _numeric(ref_point, "超体积参考点")
    if points.shape == (0,):
        points = points.reshape(0, dimensions)
    if reference.shape != (dimensions,) or points.ndim != 2 or points.shape[1] != dimensions:
        raise ValueError("超体积点与参考点维数不一致。")
    return points[np.all(points < reference, axis=1)], reference


def compute_hypervolume_2d(points_min: np.ndarray, ref_point: tuple[float, float]) -> float:
    """计算二维最小化空间中支配矩形的精确并集面积。"""
    points, reference = _hypervolume_inputs(points_min, ref_point, 2)
    if not len(points):
        return 0.0
    ordered = points[np.lexsort((points[:, 1], points[:, 0]))]
    previous_y = np.r_[reference[1], np.minimum.accumulate(ordered[:-1, 1])]
    return float(np.dot(reference[0] - ordered[:, 0], np.maximum(previous_y - ordered[:, 1], 0)))


def compute_hypervolume(points_min: np.ndarray, ref_point) -> float:
    """精确计算二维面积或逐层求和的三维支配体积。"""
    reference = _numeric(ref_point, "超体积参考点")
    if reference.shape == (2,):
        return compute_hypervolume_2d(points_min, reference)
    points, reference = _hypervolume_inputs(points_min, reference, 3)
    if not len(points):
        return 0.0
    front = points[compute_pareto_mask(points, [False] * 3)]
    edges = np.r_[np.unique(front[:, 0]), reference[0]]
    return float(sum(
        (right - left) * compute_hypervolume_2d(front[front[:, 0] <= left, 1:], reference[1:])
        for left, right in zip(edges[:-1], edges[1:])
    ))


def _stairs(points, reference):
    """沿第一维分段给出未被支配区域的第二维上界。"""
    left, ceiling = -np.inf, reference[1]
    for right, value in points[np.lexsort((points[:, 1], points[:, 0]))]:
        if value < ceiling:
            yield left, right, ceiling
            left, ceiling = right, value
    yield left, reference[0], ceiling


def _hypervolume_gain(samples, observed, reference):
    """精确计算每个候选相对于已观测前沿的新增支配体积。"""
    reference = _numeric(reference, "超体积参考点")
    samples = _numeric(samples, "候选目标")
    if reference.shape not in ((2,), (3,)) or samples.ndim == 0 or samples.shape[-1] != len(reference):
        raise ValueError("新增超体积要求候选与参考点具有相同的二维或三维目标。")
    points, reference = _hypervolume_inputs(observed, reference, len(reference))
    if len(points):
        points = points[compute_pareto_mask(points, [False] * len(reference))]

    def width(value, lower, upper):
        return np.maximum(upper - np.maximum(value, lower), 0)

    gain = np.zeros(samples.shape[:-1])
    if len(reference) == 2:
        for lower, upper, ceiling in _stairs(points, reference):
            gain += width(samples[..., 0], lower, upper) * np.maximum(ceiling - samples[..., 1], 0)
        return gain
    edges = np.r_[-np.inf, np.unique(points[:, 0]), reference[0]]
    for left, right in zip(edges[:-1], edges[1:]):
        x_width = width(samples[..., 0], left, right)
        covering = points[points[:, 0] <= left, 1:]
        for lower, upper, ceiling in _stairs(covering, reference[1:]):
            gain += x_width * width(samples[..., 1], lower, upper) * np.maximum(ceiling - samples[..., 2], 0)
    return gain


def objective_scaling(values_min):
    """求观测目标的理想点及尺度，为恒定目标保留有限的正尺度。"""
    values = _numeric(values_min, "观测目标")
    if values.ndim != 2 or not values.size:
        raise ValueError("目标归一化需要非空的二维矩阵。")
    ideal = values.min(axis=0)
    span = np.ptp(values, axis=0)
    return ideal, np.where(span > 0, span, np.maximum(1, np.abs(ideal) * .05))


def _category_token(value):
    if not isinstance(value, str) or not value.strip():
        raise ValueError("分类因子须为非空文本。")
    record = get_adjuvant(value)
    return record["key"] if record else " ".join(value.casefold().split())


class FeatureSpace:
    """管理制剂因子范围、物性描述符、分类编码和候选采样。"""

    def __init__(self, feature_specs):
        self.specs = {}
        self.continuous = {}
        self.categorical = {}
        self._encodings = {}
        self._labels = {}
        if not feature_specs:
            raise ValueError("请至少指定一个制剂因子。")
        for spec in feature_specs:
            name, kind = spec.get("name"), spec.get("type")
            if not isinstance(name, str) or not name or name in self.specs:
                raise ValueError("制剂因子名必须非空且不重复。")
            if kind == "continuous":
                if "low" not in spec or "high" not in spec:
                    raise ValueError(f"连续因子 {name} 需要上下界。")
                low, high = _numeric([spec["low"], spec["high"]], f"连续因子 {name} 的上下界")
                if low > high:
                    raise ValueError(f"连续因子 {name} 的上下界次序有误。")
                self.continuous[name] = (low, high)
            elif kind == "categorical":
                options = spec.get("choices", ())
                if not options:
                    raise ValueError(f"分类因子 {name} 需要非空的文本选项。")
                tokens = {}
                for choice in options:
                    tokens.setdefault(_category_token(choice), choice)
                self.categorical[name] = tuple(tokens.values())
                self._encodings[name] = self._category_codes(tokens)
                self._labels[name] = {token: index for index, token in enumerate(tokens)}
            else:
                raise ValueError(f"无法识别因子 {name} 的类型：{kind}")
            self.specs[name] = kind

    @staticmethod
    def _category_codes(tokens):
        descriptors, other = {}, []
        for token, value in tokens.items():
            record = get_adjuvant(value)
            if record:
                descriptors[token] = [record[key] for key in ADJUVANT_DESCRIPTORS]
            else:
                other.append(token)
        center = np.mean(list(descriptors.values()), axis=0) if descriptors else np.empty(0)
        zero = np.zeros(len(other))
        indicators = dict(zip(other, np.eye(len(other))))
        codes = {token: np.r_[descriptors.get(token, center), indicators.get(token, zero)] for token in tokens}
        return codes, center, zero

    def _continuous_values(self, frame, name):
        values = _numeric(frame[name], f"连续因子 {name}")
        low, high = self.continuous[name]
        if np.any((values < low) | (values > high)):
            raise ValueError(f"连续因子 {name} 超出 [{low:g}, {high:g}]。")
        return values

    def _check_columns(self, frame):
        missing = set(self.specs).difference(frame.columns)
        if missing:
            raise ValueError(f"试验缺失制剂因子：{', '.join(sorted(missing))}")
        if not frame.columns.is_unique:
            raise ValueError("试验数据含重复列。")

    def encode(self, frame):
        """数值列保持原值，助剂用描述符，其他分类用均值填充与独热编码。"""
        self._check_columns(frame)
        blocks = []
        for name, kind in self.specs.items():
            if kind == "continuous":
                blocks.append(self._continuous_values(frame, name)[:, None])
                continue
            codes, center, zero = self._encodings[name]
            rows = []
            for raw in frame[name]:
                token = _category_token(raw)
                if token in codes:
                    rows.append(codes[token])
                else:
                    record = get_adjuvant(raw)
                    values = [record[key] for key in ADJUVANT_DESCRIPTORS] if record and center.size else center
                    rows.append(np.r_[values, zero])
            blocks.append(np.asarray(rows).reshape(len(frame), center.size + zero.size))
        return np.column_stack(blocks)

    def design_coordinates(self, frame):
        """返回归一化连续值和稳定的分类编号，用于计算制剂因子间距。"""
        self._check_columns(frame)
        columns = []
        for name, (low, high) in self.continuous.items():
            columns.append((self._continuous_values(frame, name) - low) / (high - low if high > low else 1))
        for name, labels in self._labels.items():
            values = []
            for raw in frame[name]:
                token = _category_token(raw)
                label = labels.get(token)
                if label is None:
                    label = -1 - int.from_bytes(blake2b(token.encode("utf-8"), digest_size=6).digest(), "big")
                values.append(label)
            columns.append(values)
        return np.column_stack(columns)

    def factor_differences(self, designs, design):
        """返回逐因子差异，分类因子的差异为 0 或 1。"""
        split = len(self.continuous)
        continuous = np.abs(designs[..., :split] - design[..., :split])
        categorical = designs[..., split:] != design[..., split:]
        return np.concatenate((continuous, categorical), axis=-1)

    def distances(self, first, second):
        """计算归一化连续距离与分类错配组成的混合距离。"""
        split = len(self.continuous)
        result = np.zeros((len(first), len(second)))
        if split:
            result += cdist(first[:, :split], second[:, :split], metric="sqeuclidean")
        if self.categorical:
            result += len(self.categorical) * cdist(first[:, split:], second[:, split:], metric="hamming")
        return np.sqrt(result)

    def candidate_pool(self, history, pareto_mask, rng, allowed_choices=None):
        """生成全局拉丁超立方候选及 Pareto 前沿邻域候选。"""
        allowed_choices = allowed_choices or {}
        if set(allowed_choices).difference(self.categorical):
            raise ValueError("候选约束必须引用已有的分类因子。")
        categories = {}
        for name, choices in self.categorical.items():
            requested = allowed_choices.get(name, choices)
            requested = [requested] if isinstance(requested, str) else requested
            allowed = {_category_token(value) for value in requested}
            categories[name] = [choice for choice in choices if _category_token(choice) in allowed]
            if not categories[name]:
                raise ValueError(f"分类因子 {name} 没有满足约束的选项。")

        varying = [name for name, (low, high) in self.continuous.items() if high > low]
        if not varying and prod(map(len, categories.values())) <= 4096:
            frame = pd.DataFrame(product(*categories.values()), columns=list(categories))
            for name, (low, _) in self.continuous.items():
                frame[name] = low
            return frame[list(self.specs)]

        mask = np.asarray(pareto_mask, dtype=bool)
        if mask.shape != (len(history),) or not mask.any():
            raise ValueError("局部采样需要与历史表对应的非空 Pareto 前沿。")
        n_global, n_local = 1536, 512
        global_pool, local_pool = {}, {}
        anchors = history.iloc[np.flatnonzero(mask)[rng.integers(mask.sum(), size=n_local)]]
        if varying:
            lhs = qmc.LatinHypercube(d=len(varying), seed=int(rng.integers(2**31))).random(n_global)
        dimensions = {name: index for index, name in enumerate(varying)}
        for name, (low, high) in self.continuous.items():
            if name in dimensions:
                span = high - low
                global_pool[name] = low + lhs[:, dimensions[name]] * span
                local_pool[name] = np.clip(anchors[name].to_numpy(dtype=float) + rng.normal(0, .10 * span, n_local), low, high)
            else:
                global_pool[name] = np.repeat(low, n_global)
                local_pool[name] = np.repeat(low, n_local)
        for name, choices in categories.items():
            global_pool[name] = rng.permutation(np.resize(choices, n_global))
            local_pool[name] = rng.choice(choices, size=n_local)
            by_token = {_category_token(choice): choice for choice in choices}
            anchor_values = anchors[name].map(lambda value: by_token.get(_category_token(value)))
            retain = anchor_values.notna() & (rng.random(n_local) < .75)
            local_pool[name] = np.where(retain, anchor_values, local_pool[name])
        return pd.concat([pd.DataFrame(global_pool), pd.DataFrame(local_pool)], ignore_index=True)[
            list(self.specs)
        ].drop_duplicates(ignore_index=True)


_FIT_LOCK = RLock()


def _optimize_kernel(objective, initial, bounds):
    result = minimize(
        objective, initial, jac=True, bounds=bounds, method="L-BFGS-B",
        options={"maxls": 60, "ftol": 1e-9},
    )
    if not np.isfinite(result.fun):
        raise RuntimeError("高斯过程核参数拟合未得到有限的边际似然。")
    if not result.success:
        warnings.warn("一次高斯过程核参数搜索未完全收敛，其似然仍参与多起点比较。", ConvergenceWarning, stacklevel=2)
    return result.x, result.fun


def _fit_gp(x, y, seed):
    model = GaussianProcessRegressor(
        kernel=ConstantKernel(1.0) * Matern(nu=2.5) + WhiteKernel(noise_level=1e-3),
        normalize_y=True, n_restarts_optimizer=3, random_state=seed, optimizer=_optimize_kernel,
    )
    with _FIT_LOCK, threadpool_limits(limits=1), warnings.catch_warnings():
        warnings.filterwarnings("ignore", message="The optimal value found for dimension.*", category=ConvergenceWarning)
        model.fit(x, y)
    return model


def _expected_improvement(mean, std, best):
    std = np.maximum(std, 1e-12)
    improvement = best - mean
    z = improvement / std
    return np.maximum(improvement * norm.cdf(z) + std * norm.pdf(z), 0)


class MultiObjectiveBayesianOptimizer:
    """用 EHVI-MC 或 ParEGO 对历史配方建模、建议新样本并预测响应面。"""

    def __init__(self, feature_specs, objective_cols, maximize=None, acquisition="ehvi_mc", random_state=42):
        self.space = FeatureSpace(feature_specs)
        self.objective_cols = list(objective_cols)
        self.maximize = list(maximize) if maximize is not None else [
            name in {"retention_mg_cm2", "encapsulation_eff_pct", "emulsion_stability_pct", "rainfastness_pct"}
            for name in self.objective_cols
        ]
        if (len(self.objective_cols) not in (2, 3) or len(set(self.objective_cols)) != len(self.objective_cols)
                or len(self.maximize) != len(self.objective_cols)):
            raise ValueError("请指定两个或三个互不重复的目标及相应的优化方向。")
        if set(self.objective_cols).intersection(self.space.specs):
            raise ValueError("优化目标和制剂因子须使用不同列。")
        if acquisition not in ("ehvi_mc", "parego"):
            raise ValueError("采集函数仅支持 ehvi_mc 或 parego。")
        self.acquisition = acquisition
        self.random_state = random_state
        self._sign = np.where(self.maximize, -1.0, 1.0)
        self.models = []

    def fit(self, frame):
        """从已观测试验拟合各目标的高斯过程和归一化尺度。"""
        if len(frame) < 2:
            raise ValueError("高斯过程需要至少两条已观测试验。")
        missing = set(self.objective_cols).difference(frame.columns)
        if missing:
            raise ValueError(f"缺失优化目标列：{', '.join(sorted(missing))}")
        encoded = self.space.encode(frame)
        y = _numeric(frame[self.objective_cols], "优化目标")
        scaler = StandardScaler()
        x = scaler.fit_transform(encoded)
        rng = np.random.default_rng(self.random_state)
        models = [_fit_gp(x, target, int(rng.integers(2**31))) for target in y.T]
        self.scaler, self.models = scaler, models
        self._train_x, self._train_y = x, y
        self._train_features = frame[list(self.space.specs)].reset_index(drop=True).copy()
        self._ideal, self._scale = objective_scaling(y * self._sign)
        self._observed = self._normalized(y)
        self._reference = np.full(len(self.objective_cols), 1.1)
        return self

    def _normalized(self, values):
        return (values * self._sign - self._ideal) / self._scale

    def _predictions(self, x):
        with _FIT_LOCK, threadpool_limits(limits=1):
            values = [model.predict(x, return_std=True) for model in self.models]
        return np.column_stack([item[0] for item in values]), np.column_stack([item[1] for item in values])

    def _parego_scores(self, x, selected, predicted, rng):
        weights = rng.dirichlet(np.ones(len(self.objective_cols)))
        targets, train = self._observed, self._train_x
        if selected:
            targets = np.vstack((targets, predicted[selected]))
            train = np.vstack((train, x[selected]))
        weighted = targets * weights
        scalar = weighted.max(axis=1) + .05 * weighted.sum(axis=1)
        model = _fit_gp(train, scalar, int(rng.integers(2**31)))
        with _FIT_LOCK, threadpool_limits(limits=1):
            mean, std = model.predict(x, return_std=True)
        return _expected_improvement(mean, std, scalar.min())

    def _draws(self, rng):
        draws = rng.standard_normal((32, len(self.objective_cols)))
        return np.concatenate((draws, -draws))

    def _ehvi(self, predicted, spread, observed, draws):
        samples = predicted[:, None, :] + spread[:, None, :] * draws[None, :, :]
        return _hypervolume_gain(samples, observed, self._reference)

    def _condition_variance(self, x, index, variance, projections, factors):
        """以预测均值构造虚拟观测，更新 Kriging Believer 的条件方差。"""
        y_scales = np.std(self._train_y, axis=0)
        y_scales[y_scales <= 10 * np.finfo(float).eps] = 1
        with _FIT_LOCK, threadpool_limits(limits=1):
            for goal, model in enumerate(self.models):
                projected = projections[goal]
                cross = model.kernel_(x, x[index:index + 1])[:, 0] - projected.T @ projected[:, index]
                cross *= y_scales[goal]**2
                for preceding in factors[goal]:
                    cross -= preceding * preceding[index]
                cross[index] = variance[index, goal]
                factor = cross / np.sqrt(max(variance[index, goal], 1e-24))
                factors[goal].append(factor)
                variance[:, goal] = np.maximum(variance[:, goal] - factor**2, 0)

    def select_from_pool(self, observed_df, candidate_features) -> int:
        """只读取候选的制剂因子，返回候选表中下一试验的行位置。"""
        if candidate_features.empty:
            raise ValueError("候选试验池为空。")
        self.fit(observed_df)
        x = self.scaler.transform(self.space.encode(candidate_features))
        rng = np.random.default_rng(self.random_state)
        if self.acquisition == "parego":
            scores = self._parego_scores(x, [], None, rng)
        else:
            mean, std = self._predictions(x)
            scores = self._ehvi(self._normalized(mean), std / self._scale, self._observed, self._draws(rng)).mean(axis=1)
        return int(np.argmax(scores))

    def suggest(self, df, batch_size=3, *, allowed_choices=None, candidate_filter=None) -> dict:
        """返回与历史点及同批建议保持间距的一组新配方。"""
        if not isinstance(batch_size, Integral) or isinstance(batch_size, bool) or not 1 <= batch_size <= 5:
            raise ValueError("每批建议试验数须为 1 至 5 的整数。")
        self.fit(df)
        rng = np.random.default_rng(self.random_state)
        mask = compute_pareto_mask(self._train_y, self.maximize)
        pool = self.space.candidate_pool(self._train_features, mask, rng, allowed_choices)
        if candidate_filter is not None:
            keep = np.asarray(candidate_filter(pool), dtype=bool)
            if keep.shape != (len(pool),):
                raise ValueError("候选筛选器须返回与候选行一一对应的布尔掩码。")
            pool = pool.loc[keep]
        if pool.empty:
            raise ValueError("没有满足当前约束的候选，请调整助剂或工艺范围。")
        coordinates = self.space.design_coordinates(pool)
        history = self.space.design_coordinates(self._train_features)
        available = self.space.distances(coordinates, history).min(axis=1) >= .035
        if available.sum() < batch_size:
            raise ValueError("与历史试验有足够间距的候选不足，请减少批量或调整约束。")

        x = self.scaler.transform(self.space.encode(pool))
        mean, std = self._predictions(x)
        predictions = self._normalized(mean)
        variance = std**2
        draws = self._draws(rng)
        observed = self._observed.copy()
        penalization = np.ones(len(pool))
        factors = [[] for _ in self.models]
        selected, recommendations = [], []
        if self.acquisition == "ehvi_mc" and batch_size > 1:
            with _FIT_LOCK, threadpool_limits(limits=1):
                projections = [
                    solve_triangular(model.L_, model.kernel_(model.X_train_, x), lower=True) for model in self.models
                ]

        for step in range(batch_size):
            if not available.any():
                raise ValueError("候选点间距不足，无法选满本批试验。请减少批量或放宽约束。")
            if self.acquisition == "ehvi_mc":
                scores = self._ehvi(predictions, np.sqrt(variance) / self._scale, observed, draws).mean(axis=1)
            else:
                scores = self._parego_scores(x, selected, predictions, rng)
            index = int(np.argmax(np.where(available, scores * penalization, -np.inf)))
            selected.append(index)
            original_gain = self._ehvi(predictions[index:index + 1], std[index:index + 1] / self._scale, self._observed, draws)
            recommendations.append({
                **pool.iloc[index].to_dict(),
                "pred_mean": dict(zip(self.objective_cols, map(float, mean[index]))),
                "pred_std": dict(zip(self.objective_cols, map(float, std[index]))),
                "acq_score": float(scores[index]), "improves_pareto": float(np.mean(original_gain > 0)),
            })
            differences = self.space.distances(coordinates, coordinates[index:index + 1])[:, 0]
            available &= differences >= .10
            penalization *= -np.expm1(-.5 * (differences / .20)**2)
            if self.acquisition == "ehvi_mc" and step + 1 < batch_size:
                self._condition_variance(x, index, variance, projections, factors)
                observed = np.vstack((observed, predictions[index]))

        reference = self._ideal + self._reference * self._scale
        return {
            "recommendations": recommendations, "pareto_mask": mask, "reference_point": tuple(reference),
            "hypervolume": compute_hypervolume(self._train_y * self._sign, reference),
            "feature_importance": self._feature_importance(rng),
        }

    def _feature_importance(self, rng):
        with _FIT_LOCK, threadpool_limits(limits=1):
            base = np.column_stack([model.predict(self._train_x) for model in self.models])
            weights = np.empty((len(self.space.specs), len(self.models)))
            for index, name in enumerate(self.space.specs):
                samples = []
                for _ in range(4):
                    permuted = self._train_features.copy()
                    permuted[name] = rng.permutation(permuted[name].to_numpy())
                    samples.append(self.space.encode(permuted))
                x = self.scaler.transform(np.concatenate(samples))
                shifted = np.column_stack([model.predict(x) for model in self.models])
                weights[index] = np.sqrt(np.mean((shifted - np.tile(base, (4, 1)))**2, axis=0))
        totals = weights.sum(axis=0)
        weights /= np.where(totals > 0, totals, 1)
        return {goal: dict(zip(self.space.specs, map(float, values)))
                for goal, values in zip(self.objective_cols, weights.T)}

    def predict_surface(self, feature_x, feature_y, fixed_values, target_col, grid_size=25):
        """在两个连续制剂因子的网格上返回 X、Y 与目标预测矩阵 Z。"""
        if not self.models:
            raise ValueError("请先拟合优化模型。")
        if feature_x == feature_y or any(feature not in self.space.continuous for feature in (feature_x, feature_y)):
            raise ValueError("预测响应面需选择两个不同的连续因子。")
        if (target_col not in self.objective_cols or not isinstance(grid_size, Integral)
                or isinstance(grid_size, bool) or grid_size < 2):
            raise ValueError("目标须已拟合，网格边长须为至少 2 的整数。")
        axes = [np.linspace(*self.space.continuous[feature], grid_size) for feature in (feature_x, feature_y)]
        xx, yy = np.meshgrid(*axes)
        defaults = {name: float(self._train_features[name].median()) for name in self.space.continuous}
        defaults.update({name: self._train_features[name].mode().iat[0] for name in self.space.categorical})
        fixed_values = fixed_values or {}
        if set(fixed_values).difference(defaults):
            raise ValueError("响应面固定参数中存在未知因子。")
        for name in fixed_values.keys() & self.space.categorical.keys():
            registered = {_category_token(value) for value in (*self.space.categorical[name], *self._train_features[name])}
            if _category_token(fixed_values[name]) not in registered:
                raise ValueError(f"响应面因子 {name} 的固定分类未注册。")
        values = {**defaults, **fixed_values, feature_x: xx.ravel(), feature_y: yy.ravel()}
        x = self.scaler.transform(self.space.encode(pd.DataFrame(values)))
        with _FIT_LOCK, threadpool_limits(limits=1):
            z = self.models[self.objective_cols.index(target_col)].predict(x).reshape(xx.shape)
        return xx, yy, z


def recommendations_to_frame(recommendations) -> pd.DataFrame:
    """将建议结果的目标预测均值与标准差展开为独立数据列。"""
    return pd.DataFrame([
        {**{key: value for key, value in row.items() if key not in ("pred_mean", "pred_std")},
         **{f"pred_mean_{key}": value for key, value in row["pred_mean"].items()},
         **{f"pred_std_{key}": value for key, value in row["pred_std"].items()}}
        for row in recommendations
    ])
