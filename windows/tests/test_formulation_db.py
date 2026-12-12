"""助剂目录、配方导入与实测样本回写回归测试。"""

from io import BytesIO

import numpy as np
from openpyxl import load_workbook
import pandas as pd
import pytest

from core.formulation_db import (
    ADJUVANT_CATEGORIES,
    ADJUVANT_DB,
    BIODEGRADABILITY_LEVELS,
    BUILTIN_CASES,
    DATA_DISCLAIMER,
    ECO_TIERS,
    adjuvant_dataframe,
    append_measured_sample,
    generate_excel_template,
    get_adjuvant,
    is_high_risk_adjuvant,
    load_builtin_dataset,
    load_user_dataset,
    recommend_green_adjuvants,
)
from core.optimizer import MultiObjectiveBayesianOptimizer


def test_catalogue_fields_and_lookups():
    fields = {
        "key", "name_zh", "name_en", "category", "hlb", "cmc_mg_l", "surface_tension_mn_m",
        "eco_toxicity_tier", "biodegradability", "eco_score", "cost_cny_per_kg",
        "recommended_dosage_pct", "compatibility_notes",
    }
    assert len(ADJUVANT_DB) >= 32
    assert set(adjuvant_dataframe()["category"]) == set(ADJUVANT_CATEGORIES)
    for key, record in ADJUVANT_DB.items():
        assert fields <= record.keys() and record["key"] == key
        assert 0 <= record["hlb"] <= 20 and 1 <= record["eco_score"] <= 10
        assert record["cmc_mg_l"] >= 0 and record["surface_tension_mn_m"] > 0
        assert record["cost_cny_per_kg"] > 0 and 0 < record["recommended_dosage_pct"] <= 100
        assert record["eco_toxicity_tier"] in ECO_TIERS
        assert record["biodegradability"] in BIODEGRADABILITY_LEVELS
        assert record["compatibility_notes"]
    for alias in ("APG - 0810", "alkyl polyglucoside C8-C10", "烷基糖苷0810"):
        assert get_adjuvant(alias)["key"] == "apg_0810"
    assert is_high_risk_adjuvant(" NP-10 ")
    assert not is_high_risk_adjuvant("吐温80")
    assert get_adjuvant("未知材料") is None


def test_green_recommendations_and_silicone_filtering():
    category = ADJUVANT_CATEGORIES[0]
    full = recommend_green_adjuvants("rice_leaf_microstructure", category=category, top_k=30)
    assert "trisiloxane_silwet" in {record["key"] for record in full}
    picks = recommend_green_adjuvants(
        "rice_leaf_microstructure", allow_silicone=False, max_eco_score=3, category=category, top_k=4,
    )
    assert len(picks) == 4
    assert all(p["eco_score"] <= 3 and not is_high_risk_adjuvant(p["key"]) for p in picks)
    silicone_filtered = recommend_green_adjuvants(allow_silicone=False, category=category, top_k=30)
    assert "trisiloxane_silwet" not in {record["key"] for record in silicone_filtered}


def test_replacement_reasons_and_value_order():
    previous = get_adjuvant("np_10")
    replacements = recommend_green_adjuvants(replace_key=" NP-10 ")
    scores = [row["suitability_score"] for row in replacements]
    assert len(replacements) == 6 and scores == sorted(scores, reverse=True)
    for row in replacements:
        assert row["eco_score_reduction"] == pytest.approx(previous["eco_score"] - row["eco_score"])
        assert row["tension_diff_mn_m"] == pytest.approx(row["surface_tension_mn_m"] - previous["surface_tension_mn_m"])
        assert "小麦" in row["reason"] and "生态分" in row["reason"]
        assert not is_high_risk_adjuvant(row["key"])


@pytest.mark.parametrize(("case_key", "rows", "stability"), (
    ("wheat_wax_nanoemulsion", 32, "emulsion_stability_pct"),
    ("apple_leaf_microcapsule", 30, "rainfastness_pct"),
    ("botanical_ew_formulation", 28, "emulsion_stability_pct"),
))
def test_builtin_case_is_plausible_and_isolated(case_key, rows, stability):
    assert case_key in BUILTIN_CASES
    frame, meta = load_builtin_dataset(case_key)
    primary = meta["primary_retention_col"]
    assert len(frame) == rows
    assert set((*meta["feature_cols"], *meta["all_objectives"])).issubset(frame)
    assert meta["maximize"] == [False, True, False]
    assert meta["objective_directions"][stability] is True
    assert meta["title"] == meta["name"] == frame.attrs["case_name"]
    assert frame.attrs["data_disclaimer"] == meta["data_disclaimer"] == DATA_DISCLAIMER
    assert frame["contact_angle_deg"].between(10, 150).all()
    assert frame[stability].between(40, 100).all()
    assert frame["eco_cost_index"].between(0, 15).all()
    bounds = (55, 100) if primary == "encapsulation_eff_pct" else (.2, 4)
    assert frame[primary].between(*bounds).all()
    assert frame["contact_angle_deg"].corr(frame[primary]) < -.60
    other, copied = load_builtin_dataset(case_key)
    pd.testing.assert_frame_equal(other, frame)
    frame.loc[0, "contact_angle_deg"] = 150.0
    meta["feature_specs"][0]["choices"].clear()
    assert other.loc[0, "contact_angle_deg"] != 150
    assert copied["feature_specs"][0]["choices"]


def test_excel_template_round_trip(workspace_tmp):
    path = workspace_tmp / "试验 模板.xlsx"
    path.write_bytes(generate_excel_template())
    workbook = load_workbook(path, read_only=True)
    try:
        assert workbook.sheetnames == ["实验数据", "填写说明"]
        assert "contact_angle_deg" in [cell.value for cell in workbook["实验数据"][1]]
    finally:
        workbook.close()
    with path.open("rb") as source:
        frame, meta = load_user_dataset(source)
    assert meta["key"] == "wheat_wax_nanoemulsion"
    assert len(frame) == 3 and frame["contact_angle_deg"].notna().all()
    assert frame.attrs["data_disclaimer"] == "数据来自本次导入的实验表。"


@pytest.mark.parametrize("encoding", ("utf-8-sig", "gb18030"))
def test_csv_unicode_paths_headers_and_material_aliases(workspace_tmp, wheat_dataset, encoding):
    frame, meta = wheat_dataset
    frame = frame.iloc[:3].copy()
    frame["adjuvant_type"] = [" 吐温 80 ", "APG - 0810", "壬基酚聚氧乙烯醚"]
    path = workspace_tmp / "实验 配方.csv"
    frame.rename(columns={"adjuvant_type": meta["field_labels"]["adjuvant_type"]}).to_csv(path, encoding=encoding, index=False)
    from_file, _ = load_user_dataset(path)
    from_buffer, _ = load_user_dataset(BytesIO(path.read_bytes()), meta["key"])
    assert from_file["adjuvant_type"].tolist() == ["tween_80", "apg_0810", "np_10"]
    pd.testing.assert_frame_equal(from_file, from_buffer)


@pytest.mark.parametrize(("damage", "message"), (
    ("missing", "缺失"), ("duplicate", "重复"), ("empty", "为空"),
    ("nonfinite", "非有限"), ("missing_value", "缺失值"), ("angle", "接触角"),
))
def test_rejects_dirty_experiment_data(wheat_dataset, damage, message):
    frame, meta = wheat_dataset
    sample = frame.iloc[:3].copy()
    if damage == "missing":
        sample = sample.drop(columns="eco_cost_index")
    elif damage == "duplicate":
        sample["contact_angle_deg_duplicate"] = sample["contact_angle_deg"]
        sample = sample.rename(columns={"contact_angle_deg_duplicate": " contact_angle_deg "})
    elif damage == "empty":
        sample = sample.iloc[:0]
    else:
        sample.loc[0, "contact_angle_deg"] = {"nonfinite": np.inf, "missing_value": np.nan, "angle": 180}[damage]
    with pytest.raises(ValueError, match=message):
        load_user_dataset(BytesIO(sample.to_csv(index=False).encode("utf-8")), meta["key"])


def test_append_measured_sample_can_drive_optimization(wheat_dataset):
    frame, meta = wheat_dataset
    params = frame.loc[0, list(meta["feature_cols"])].to_dict()
    sample = append_measured_sample(frame, meta, params, 42.25)
    appended = sample.iloc[-1]
    assert len(sample) == len(frame) + 1 and len(frame) == 32
    assert appended["run_id"] == frame["run_id"].max() + 1
    assert appended["contact_angle_deg"] == 42.25
    assert sample.attrs == frame.attrs
    assert "实测" in appended["measurement_source"] and "估算" in appended["measurement_source"]
    assert np.isfinite(sample[list(meta["all_objectives"])]).all().all()
    optimizer = MultiObjectiveBayesianOptimizer(meta["feature_specs"], meta["objective_cols"], meta["maximize"])
    suggestion = optimizer.suggest(sample, batch_size=1)
    assert len(suggestion["recommendations"]) == 1
    assert len(suggestion["pareto_mask"]) == len(sample)


def test_append_validates_values_and_preserves_measured_goals(wheat_dataset):
    frame, meta = wheat_dataset
    params = frame.loc[0, list(meta["feature_cols"])].to_dict()
    with pytest.raises(ValueError, match="接触角"):
        append_measured_sample(frame, meta, params, -1)
    with pytest.raises(ValueError, match="设计范围"):
        append_measured_sample(frame, meta, dict(params, shear_rpm=100), 50)
    sample = append_measured_sample(frame, meta, params, 50, retention_or_stability=2.47, eco_cost_index=2.31)
    assert sample["retention_mg_cm2"].iloc[-1] == 2.47
    assert sample["eco_cost_index"].iloc[-1] == 2.31


@pytest.mark.parametrize("bad", ("0", "-1", "NaN", "inf", "-inf", "100.01", "未知", "TRUE"))
def test_field_retention_rejects_bad_nonblank(wheat_dataset, bad):
    frame = wheat_dataset[0].head(1).assign(field_retention_pct=bad)
    with pytest.raises(ValueError, match="田间滞留率"):
        load_user_dataset(BytesIO(frame.to_csv(index=False).encode()))


def test_field_retention_template_roundtrip_and_guard(wheat_dataset):
    from core.report_export import export_excel_report

    df, meta = load_user_dataset(BytesIO(generate_excel_template()))
    assert df.field_retention_pct.isna().all()
    assert meta["field_labels"]["field_retention_pct"] == "田间滞留率 (%)"
    df["field_retention_pct"] = [" ", "3.2e1", "100"]
    df = df.rename(columns={"field_retention_pct": "田间滞留率 (%)"})
    loaded, _ = load_user_dataset(BytesIO(df.to_csv(index=False).encode()))
    again, _ = load_user_dataset(BytesIO(export_excel_report(history_df=loaded)))
    assert pd.isna(again.field_retention_pct.iat[0]) and again.field_retention_pct.tolist()[1:] == [32, 100]
    with pytest.raises(ValueError, match="当前为顶视图或大俯角铺展参考，不能将接触角写入配方表。"):
        append_measured_sample(None, None, None, 0, perspective_mode="TOP_DOWN_FALLBACK")
    params = loaded.loc[0, list(meta["feature_cols"])].to_dict()
    with pytest.raises(ValueError, match="禁用估算"):
        append_measured_sample(loaded, meta, params, 50, allow_estimated=False)
    out = append_measured_sample(loaded, meta, dict(params, emulsion_stability_pct=78, field_retention_pct=37),
                                 50, 1.5, 2, "OBLIQUE_CORRECTED", False)
    assert out.iloc[-1].field_retention_pct == 37 and "估算" not in out.iloc[-1].measurement_source


def test_csv_formula_protection():
    from core.formulation_db import safe_csv_cell

    for value in ("=cmd()", "+CMD", "-1+2", "@sum", "\t123", "\rfoo", "  =foo", "＋SUM(A2)"):
        assert safe_csv_cell(value) == "'" + value
    for value in ("+1", "-2", "-.123", "3.0E+2", "+1e-4", 5, None):
        assert safe_csv_cell(value) == value
