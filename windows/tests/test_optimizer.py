"""检验 Pareto、超体积、描述符编码与贝叶斯批推荐。"""

import numpy as np
import pandas as pd
import pytest

from core.formulation_db import ADJUVANT_DESCRIPTORS, get_adjuvant, is_high_risk_adjuvant, load_builtin_dataset
from core.optimizer import (
    FeatureSpace,
    MultiObjectiveBayesianOptimizer,
    _hypervolume_gain,
    compute_hypervolume,
    compute_hypervolume_2d,
    compute_pareto_mask,
    objective_scaling,
    recommendations_to_frame,
)


def test_pareto_2d_retains_equal_nondominated_points():
    goals = np.array([[60, 2.0], [60, 2.0], [70, 1.6], [55, 1.8], [50, 1.5], [55, 1.7]])
    assert compute_pareto_mask(goals, [False, True]).tolist() == [True, True, False, True, True, False]


def test_pareto_3d_exact_mixed_dominance():
    goals = np.array([[58, 88, 2], [58, 88, 2], [62, 86, 3], [54, 84, 3], [54, 84, 4], [60, 90, 2.5]])
    assert compute_pareto_mask(goals, [False, True, False]).tolist() == [True, True, False, True, False, True]
    with pytest.raises(ValueError, match="有限"):
        compute_pareto_mask([[np.nan, 1]], [False, True])


def test_exact_hypervolume_and_gain_in_2d():
    points = np.array([[1, 3], [2, 2], [3, 1], [3, 3], [2, 2], [5, 0]])
    reference = (4, 4)
    assert compute_hypervolume_2d(points, reference) == 6
    assert compute_hypervolume(points, reference) == 6
    samples = np.array([[[1, 1], [3, 3], [4, 0]], [[0, 2], [3, 0], [5, 5]]])
    gain = _hypervolume_gain(samples, points, reference)
    np.testing.assert_allclose(gain, [[3, 0, 0], [3, 1, 0]], atol=1e-12)
    for sample, improvement in zip(samples.reshape(-1, 2), gain.ravel()):
        assert compute_hypervolume_2d(np.vstack((points, sample)), reference) - 6 == improvement


def test_exact_hypervolume_and_gain_in_3d():
    points = np.array([[1, 1, 2], [2, 2, 1], [3, 3, 3], [4, 0, 0]])
    reference = (4, 4, 4)
    assert compute_hypervolume(points, reference) == 22
    assert compute_hypervolume([], reference) == 0
    rng = np.random.default_rng(24)
    samples = np.vstack(([[1, 1, 1], [0, 0, 4], [3, 3, 3]], rng.uniform(-1, 5, (25, 3))))
    expected = [compute_hypervolume(np.vstack((points, sample)), reference) - 22 for sample in samples]
    np.testing.assert_allclose(_hypervolume_gain(samples, points, reference), expected, atol=1e-12)
    assert _hypervolume_gain(samples[:1], points, reference)[0] == 5


def test_objective_scaling_handles_constant_columns():
    ideal, scaling = objective_scaling([[42, 2, 3.5], [62, 2, 2.5]])
    np.testing.assert_array_equal(ideal, [42, 2, 2.5])
    np.testing.assert_array_equal(scaling, [20, 1, 1])


def test_feature_space_descriptors_and_unknown_categorical_values():
    space = FeatureSpace([
        {"name": "dose", "type": "continuous", "low": 0, "high": 1},
        {"name": "additive", "type": "categorical", "choices": ["apg_0810", "tween_80", "Lab A", "Lab B"]},
    ])
    frame = pd.DataFrame({"dose": [.1, .2, .3, .4, .5], "additive": ["APG-0810", "吐温80", "Lab A", "Lab B", "Lab C"]})
    encoded = space.encode(frame)
    expected = np.array([[get_adjuvant(name)[key] for key in ADJUVANT_DESCRIPTORS] for name in ("apg_0810", "tween_80")])
    np.testing.assert_array_equal(encoded[:, 0], frame["dose"])
    np.testing.assert_allclose(encoded[:2, 1:5], expected)
    np.testing.assert_allclose(encoded[2:, 1:5], np.tile(expected.mean(axis=0), (3, 1)))
    np.testing.assert_array_equal(encoded[:, 5:], [[0, 0], [0, 0], [1, 0], [0, 1], [0, 0]])
    coordinates = space.design_coordinates(frame)
    assert space.distances(coordinates[:1], coordinates[1:])[0, 0] == pytest.approx(np.sqrt(1.01))
    groups = FeatureSpace([{"name": "lab", "type": "categorical", "choices": ["Lab A", "Lab B"]}])
    np.testing.assert_array_equal(groups.encode(pd.DataFrame({"lab": ["Lab B", "Lab A"]})), [[0, 1], [1, 0]])


@pytest.mark.parametrize("acquisition", ("ehvi_mc", "parego"))
@pytest.mark.parametrize(("dimension", "case_key"), (
    (2, "apple_leaf_microcapsule"), (3, "wheat_wax_nanoemulsion"),
))
def test_bayesian_batch_respects_spacing_risk_and_directions(acquisition, dimension, case_key):
    frame, meta = load_builtin_dataset(case_key)
    objectives = meta["objective_cols"][:dimension]
    directions = meta["maximize"][:dimension]
    optimizer = MultiObjectiveBayesianOptimizer(meta["feature_specs"], objectives, acquisition=acquisition, random_state=8)
    assert optimizer.maximize == directions
    category = meta["categorical_col"]
    allowed = [name for name in optimizer.space.categorical[category] if not is_high_risk_adjuvant(name)]
    result = optimizer.suggest(frame, batch_size=3, allowed_choices={category: allowed})
    recs = recommendations_to_frame(result["recommendations"])
    assert len(recs) == 3 and recs[category].isin(allowed).all()
    assert not recs[category].map(is_high_risk_adjuvant).any()
    np.testing.assert_array_equal(result["pareto_mask"], compute_pareto_mask(frame[list(objectives)], directions))
    positions = optimizer.space.design_coordinates(recs)
    history = optimizer.space.design_coordinates(frame)
    spacing = optimizer.space.distances(positions, positions)
    assert np.all(spacing[np.triu_indices(len(recs), 1)] >= .10 - 1e-12)
    assert np.all(optimizer.space.distances(positions, history).min(axis=1) >= .035 - 1e-12)
    assert result["hypervolume"] > 0
    for target in objectives:
        assert np.isfinite(recs[f"pred_mean_{target}"]).all()
        assert (recs[f"pred_std_{target}"] >= 0).all()
        importance = result["feature_importance"][target]
        assert importance.keys() == set(meta["feature_cols"])
        assert sum(importance.values()) == pytest.approx(1.0)


def test_predict_surface_grid_and_errors(wheat_dataset):
    frame, meta = wheat_dataset
    optimizer = MultiObjectiveBayesianOptimizer(meta["feature_specs"], meta["objective_cols"], meta["maximize"])
    axes = ("adjuvant_pct", "oil_phase_pct")
    with pytest.raises(ValueError, match="拟合"):
        optimizer.predict_surface(*axes, {}, "contact_angle_deg")
    optimizer.fit(frame)
    xx, yy, zz = optimizer.predict_surface(*axes, {"adjuvant_type": "APG-0810"}, "contact_angle_deg", grid_size=13)
    assert xx.shape == yy.shape == zz.shape == (13, 13)
    assert np.isfinite(zz).all() and np.ptp(zz) > 0
    assert xx.min() == optimizer.space.continuous[axes[0]][0]
    assert yy.max() == optimizer.space.continuous[axes[1]][1]
    with pytest.raises(ValueError, match="两个不同"):
        optimizer.predict_surface(axes[0], axes[0], {}, "contact_angle_deg")
    with pytest.raises(ValueError, match="未注册"):
        optimizer.predict_surface(*axes, {"adjuvant_type": "不在设计范围"}, "contact_angle_deg")
    with pytest.raises(ValueError, match="网格"):
        optimizer.predict_surface(*axes, {}, "contact_angle_deg", grid_size=1)
