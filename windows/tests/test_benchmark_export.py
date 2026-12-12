"""测试离线回测的观测隔离、减施公式及报告导出。"""

from base64 import b64decode
from io import BytesIO
import re

import numpy as np
from openpyxl import load_workbook
import pandas as pd
from PIL import Image
import pytest

from core.benchmark import STRATEGIES, field_reduction_ledger, run_benchmark
from core.contact_angle import generate_synthetic_droplet_target, measure_contact_angle, run_benchmark_calibration
from core.formulation_db import DATA_DISCLAIMER, adjuvant_dataframe, load_builtin_dataset
from core.optimizer import compute_pareto_mask
from core.report_export import (
    export_calibration_report_html,
    export_excel_report,
    export_wetting_report_html,
    generate_publication_figures,
)


def _run(frame, meta, **kwargs):
    return run_benchmark(frame, meta["feature_specs"], meta["objective_cols"], meta["maximize"], **kwargs)


@pytest.fixture(scope="module")
def benchmark_data():
    frame, meta = load_builtin_dataset("wheat_wax_nanoemulsion")
    return frame, meta, _run(frame, meta, n_init=4, n_budget=9, n_seeds=2)


@pytest.fixture(scope="module")
def optical_data():
    vision = measure_contact_angle(generate_synthetic_droplet_target(97, 2.2))
    calibration = run_benchmark_calibration(angles=(30, 90, 150), tilts=(0, 3))
    physical = pd.DataFrame({
        "reference_angle_deg": [40, 65, 90, 120],
        "leafdrop_angle_deg": [40.2, 64.8, 89.9, 120.3],
        "notes": ["<script>alert(1)</script>", "重复测量", "对照", "配对"],
    })
    return vision, calibration, physical


def test_four_strategy_curves_have_same_starts_and_monotonic_best_values(benchmark_data):
    _, _, result = benchmark_data
    assert tuple(result["curves"]) == tuple(result["summary"]) == STRATEGIES
    assert result["retention_col"] == "retention_mg_cm2"
    for seed, paths in result["traces"].items():
        for chosen in paths.values():
            assert chosen[:4] == result["initial_indices"][seed]
            assert len(chosen) == len(set(chosen)) == 9
    for strategy, curve in result["curves"].items():
        assert curve["step"].tolist() == list(range(4, 10))
        assert np.all(np.diff(curve["hv_mean"]) >= -1e-12)
        assert np.all(np.diff(curve["min_angle_mean"]) <= 0)
        assert np.all(np.diff(curve["best_retention_mean"]) >= 0)
        assert (curve.filter(like="_std") >= 0).all().all()
        stats = result["summary"][strategy]
        assert 0 <= stats["reach_rate_pct"] <= 100
        assert stats["final_hv_mean"] == curve["hv_mean"].iloc[-1]
        assert stats["final_min_angle_mean"] == curve["min_angle_mean"].iloc[-1]
        assert stats["final_best_retention_mean"] == curve["best_retention_mean"].iloc[-1]


def test_future_results_never_influence_any_strategy_before_observation(wheat_dataset):
    frame, meta = wheat_dataset
    limits = {"n_init": 4, "n_budget": 9, "n_seeds": 1}
    baseline = _run(frame, meta, **limits)
    traces = baseline["traces"][0]
    never_seen = next(index for index in range(len(frame)) if all(index not in path for path in traces.values()))
    future_rows = {path[6] for path in traces.values()} | {never_seen}
    for unseen in future_rows:
        altered_frame = frame.copy()
        altered_frame.loc[unseen, list(meta["objective_cols"])] = [1.01, 200.0, .001]
        changed = _run(altered_frame, meta, **limits)
        for strategy, path in traces.items():
            prefix = path.index(unseen) + 1 if unseen in path else len(path)
            assert changed["traces"][0][strategy][:prefix] == path[:prefix], (strategy, unseen)
        if unseen == never_seen:
            assert changed["target_hypervolume"] != pytest.approx(baseline["target_hypervolume"])


def test_benchmark_identifies_capsule_retention_proxy():
    frame, meta = load_builtin_dataset("apple_leaf_microcapsule")
    result = _run(frame, meta, n_init=3, n_budget=3, n_seeds=1)
    selected = result["initial_indices"][0]
    assert result["retention_col"] == "encapsulation_eff_pct"
    assert result["curves"][STRATEGIES[0]]["best_retention_mean"].iat[0] == frame.iloc[selected]["encapsulation_eff_pct"].max()


def test_field_ledger_matches_mass_balance_and_cost_arithmetic():
    result = field_reduction_ledger(
        area_mu=10000, sprays_per_year=4, baseline_ai_g_per_mu=30, baseline_retention_pct=40,
        optimized_retention_pct=64, ai_price_cny_per_kg=180,
        baseline_adjuvant_cost_per_mu=2.5, optimized_adjuvant_cost_per_mu=3.2,
    )
    assert result["retention_ratio"] == .625
    assert result["reduction_ratio_pct"] == 37.5
    assert result["optimized_ai_g_per_mu"] == 18.75
    assert result["optimized_ai_g_per_mu"] * .64 == 30 * .40
    assert result["baseline_annual_ai_g_per_mu"] == 120
    assert result["annual_ai_saved_g_per_mu"] == 45
    assert result["annual_ai_saved_total_kg"] == 450
    assert result["ai_cost_saved_cny_per_mu"] == pytest.approx(8.1)
    assert result["adjuvant_delta_cny_per_mu"] == pytest.approx(2.8)
    assert result["net_savings_cny_per_mu"] == pytest.approx(5.3)
    assert result["total_annual_net_savings_wan"] == pytest.approx(5.3)
    assert result["annual_env_loss_reduction_kg_per_10k_mu"] == 450
    assert "用量 × 滞留率" in result["assumptions"] and "守恒" in result["assumptions"]


@pytest.mark.parametrize("overrides", (
    {"area_mu": 0}, {"sprays_per_year": 2.5}, {"sprays_per_year": -1}, {"baseline_ai_g_per_mu": -2},
    {"optimized_retention_pct": 0}, {"baseline_retention_pct": 101}, {"ai_price_cny_per_kg": np.inf},
))
def test_field_ledger_rejects_invalid_values(overrides):
    inputs = dict(area_mu=200, sprays_per_year=3, baseline_ai_g_per_mu=20,
                  baseline_retention_pct=40, optimized_retention_pct=80, ai_price_cny_per_kg=50)
    with pytest.raises(ValueError, match="[亩面积次用量滞留价]"):
        field_reduction_ledger(**{**inputs, **overrides})


def test_excel_report_contains_12_sheets_and_safe_text(benchmark_data, optical_data):
    history, _, benchmark = benchmark_data
    _, calibration, physical = optical_data
    injected = '=HYPERLINK("https://example.invalid","click")'
    vision = pd.DataFrame({injected: [injected], "theta_avg": [89.7654], "count": [1], "notes": ["+12+3"]})
    report = export_excel_report(
        vision_df=vision, calibration_df=calibration["records_df"], physical_cal_df=physical,
        recommendations_df=pd.DataFrame({"adjuvant_type": ["apg_0810"], "acq_score": [0.123]}),
        history_df=history, benchmark_result=benchmark,
        ledger_result=field_reduction_ledger(500, 2, 40, 60, 80, 150),
        adjuvants_df=adjuvant_dataframe(), benchmark_history_df=history,
    )
    workbook = load_workbook(BytesIO(report))
    try:
        assert workbook.sheetnames == [
            "视觉测角台账", "几何靶标标定", "实体对比标定", "AI处方建议", "历史配方表", "回测配方池",
            "数据来源", "回测曲线", "回测汇总", "回测轨迹", "田间减施账本", "绿色助剂库",
        ]
        sheet = workbook["视觉测角台账"]
        assert sheet["A1"].data_type == sheet["A2"].data_type == sheet["D2"].data_type == "s"
        assert sheet["A1"].value == sheet["A2"].value == injected
        assert sheet["B2"].value == 89.7654
        assert sheet["B2"].number_format == sheet["C2"].number_format == "0.0000"
        assert sheet.freeze_panes == "A2" and sheet["B1"].font.bold
        assert workbook["数据来源"]["C2"].value == DATA_DISCLAIMER
        assert workbook["回测轨迹"].max_row == benchmark["n_seeds"] * benchmark["n_budget"] * len(STRATEGIES) + 1
        assert workbook["历史配方表"].max_row == len(history) + 1
    finally:
        workbook.close()


def _validate_embedded_pngs(html, count):
    embedded = re.findall(r'data:image/png;base64,([A-Za-z0-9+/=]+)', html)
    assert len(embedded) == count
    for base64 in embedded:
        with Image.open(BytesIO(b64decode(base64, validate=True))) as image:
            assert image.format == "PNG"
            image.verify()


def test_wetting_report_has_print_styles_safe_strings_and_two_images(optical_data):
    vision, _, _ = optical_data
    report = export_wetting_report_html(
        vision, title='<script>alert("title")</script>',
        sequence_df=pd.DataFrame({"t_s": [0.0], "wetting_grade": ['<img src=x onerror="alert(1)">']}),
        notes="温度 < 25°C & 湿度 > 55%",
    )
    assert report.startswith("<!doctype html>") and "@media print" in report
    assert "&lt;script&gt;alert(&quot;title&quot;)&lt;/script&gt;" in report
    assert "温度 &lt; 25°C &amp; 湿度 &gt; 55%" in report and "<script>" not in report
    assert "&lt;img src=x onerror=" in report
    _validate_embedded_pngs(report, 2)


def test_calibration_report_includes_paired_statistics_and_bland_altman(optical_data):
    _, calibration, physical = optical_data
    report = export_calibration_report_html(calibration, physical_df=physical, title="光学标定 <复测>")
    assert report.startswith("<!doctype html>") and "@media print" in report
    assert "光学标定 &lt;复测&gt;" in report and "&lt;script&gt;" in report and "<script>" not in report
    assert all(label in report for label in ("MAE", "RMSE", "R²", "Bias", "Bland-Altman"))
    assert "0.2000" in report and "0.0500" in report
    _validate_embedded_pngs(report, 3)


def test_publication_figures_are_four_verified_300_dpi_images(benchmark_data, optical_data):
    history, meta, benchmark = benchmark_data
    vision, calibration, _ = optical_data
    mask = compute_pareto_mask(history[list(meta["objective_cols"])], meta["maximize"])
    figures = generate_publication_figures(
        history_df=history, pareto_mask=mask, vision_result=vision, calibration_result=calibration,
        benchmark_result=benchmark, pareto_subtitle="三目标 Pareto 解在接触角与叶面滞留上的投影",
        recommendations_df=pd.DataFrame({
            "pred_mean_contact_angle_deg": [38.3], "pred_mean_retention_mg_cm2": [2.45],
            "pred_std_contact_angle_deg": [1.1], "pred_std_retention_mg_cm2": [.1],
        }),
    )
    assert set(figures) == {"droplet_fitting.png", "calibration_error.png", "pareto_front.png", "benchmark_convergence.png"}
    for png in figures.values():
        with Image.open(BytesIO(png)) as image:
            assert image.format == "PNG" and min(image.size) >= 1200
            assert image.info["dpi"] == pytest.approx((300, 300), abs=.1)
            image.verify()
    with pytest.raises(ValueError, match="掩码长度"):
        generate_publication_figures(history_df=history, pareto_mask=mask[:-1])
    with pytest.raises(ValueError, match="至少"):
        generate_publication_figures()


def test_perspective_report_escapes_all_fields(optical_data):
    raw = '<img src="x" onerror="alert(1)">'
    m = dict(optical_data[0], perspective_mode=raw, baseline_method_note=raw, warnings=[raw],
             baseline_confidence=raw, apparent_theta_avg=75.1, annotated=optical_data[0]["original_bgr"])
    html = export_wetting_report_html(m, title=raw, sequence_df=pd.DataFrame([{raw: raw}]), notes=raw)
    assert "<img src=\"x\"" not in html and html.count("&lt;img") >= 8
    assert html.count("data:image/png;base64,") == 2
    for label in ("测量视角", "透视校正前表观角 (°)", "估计/设定俯角 (°)", "全向纠偏角 (°)", "基线置信度"):
        assert label in html
    m.update(perspective_mode="TOP_DOWN_FALLBACK", theta_avg=0.0)
    report = export_wetting_report_html(m)
    assert "等效铺展直径" in report and "平均接触角" not in report and "切线" not in report


@pytest.fixture
def mixed_vision_frames(optical_data):
    side = optical_data[0]
    top = measure_contact_angle(side["original_bgr"], camera_pitch_deg=65)
    assert top["perspective_mode"] == "TOP_DOWN_FALLBACK"
    assert top["spreading_factor"] == 1.0
    angles = [key for key in top if "theta" in key]
    columns = ["perspective_mode", "base_width_px", *angles, "spreading_factor"]
    return top, pd.DataFrame([side, top], columns=columns)


def test_wetting_sequence_masks_top_down_placeholders(mixed_vision_frames):
    top, frames = mixed_vision_frames
    original = frames.copy()
    report = export_wetting_report_html(top, sequence_df=frames)
    pd.testing.assert_frame_equal(frames, original)

    metrics, sequence = report.split("<h2>动态润湿</h2>")
    assert "等效铺展直径 (px)" in metrics and "短轴 (px)" in metrics
    assert "铺展因子" not in metrics and "铺展因子" in sequence
    side_row, top_row = re.findall(r"<tr>(<td>.*?)</tr>", sequence)
    cells = re.findall(r"<td>(.*?)</td>", top_row)
    assert cells[:2] == ["TOP_DOWN_FALLBACK", f"{top['base_width_px']:.4f}"]
    assert cells[2:] == ["—"] * (len(frames.columns) - 2)
    for key in ("theta_avg", "spreading_factor"):
        assert f"<td>{frames.at[0, key]:.4f}</td>" in side_row


def test_excel_vision_masks_top_down_placeholders(mixed_vision_frames):
    top, frames = mixed_vision_frames
    original = frames.copy()
    report = export_excel_report(vision_df=frames)
    pd.testing.assert_frame_equal(frames, original)

    workbook = load_workbook(BytesIO(report))
    try:
        headers, side_row, top_row = workbook["视觉测角台账"].values
        assert headers == tuple(frames.columns)
        assert top_row[:2] == ("TOP_DOWN_FALLBACK", pytest.approx(top["base_width_px"]))
        assert all(value is None for value in top_row[2:])
        for key in ("theta_avg", "spreading_factor"):
            assert side_row[headers.index(key)] == pytest.approx(frames.at[0, key])
    finally:
        workbook.close()
