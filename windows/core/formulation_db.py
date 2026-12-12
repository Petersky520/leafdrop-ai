"""绿色助剂目录、演示配方数据与实测样本回写。"""

from copy import deepcopy
import csv
import re
from io import BytesIO, StringIO
from numbers import Integral
from pathlib import Path
import unicodedata
from xml.etree.ElementTree import ParseError
from zipfile import BadZipFile

import numpy as np
import pandas as pd
from openpyxl import load_workbook
from openpyxl.utils.exceptions import InvalidFileException


ADJUVANT_CATEGORIES = ("绿色表面活性剂", "生物基油相溶剂", "天然缓释壁材", "传统高风险对照")
ECO_TIERS = ("低毒绿标", "中等关注", "高生态风险")
BIODEGRADABILITY_LEVELS = ("易生物降解", "部分降解", "难降解")
ADJUVANT_DESCRIPTORS = ("hlb", "surface_tension_mn_m", "cmc_mg_l", "eco_score")


def _adjuvant(key, zh, en, category, hlb, cmc, tension, tier, biodegradability, score, cost, dose, notes, *aliases):
    return {
        "key": key, "name_zh": zh, "name_en": en, "category": ADJUVANT_CATEGORIES[category],
        "hlb": hlb, "cmc_mg_l": cmc, "surface_tension_mn_m": tension,
        "eco_toxicity_tier": ECO_TIERS[tier], "biodegradability": BIODEGRADABILITY_LEVELS[biodegradability],
        "eco_score": score, "cost_cny_per_kg": cost, "recommended_dosage_pct": dose,
        "compatibility_notes": notes, "aliases": aliases,
    }


# 建模采用代表性的演示描述符。油相和壁材的 HLB 为配伍参考值，CMC 为 0 表示不适用。
ADJUVANT_DB = {record["key"]: record for record in (
    _adjuvant("apg_0810", "烷基糖苷 C8–C10", "Alkyl Polyglucoside C8-C10", 0,
              14.5, 780, 28.5, 0, 0, 1.8, 17, .40, "耐硬水，可与油酸甲酯复配。", "APG-0810", "烷基糖苷0810"),
    _adjuvant("apg_1214", "烷基糖苷 C12–C14", "Alkyl Polyglucoside C12-C14", 0,
              12.8, 170, 27.7, 0, 0, 1.7, 19, .35, "低泡体系需验证消泡兼容性。", "APG-1214", "烷基糖苷1214"),
    _adjuvant("tween_80", "吐温 80", "Tween 80", 0,
              15, 13, 40, 0, 0, 2.6, 19, .55, "适合制备水包油乳液。", "Polysorbate 80", "聚山梨酯80", "T-80"),
    _adjuvant("span_80", "司盘 80", "Span 80", 0,
              4.3, 0, 34, 0, 0, 2.7, 17, .50, "低 HLB，常与高 HLB 乳化剂复配。", "Sorbitan Monooleate", "山梨坦单油酸酯"),
    _adjuvant("rhamnolipid", "鼠李糖脂", "Rhamnolipid", 0,
              12, 85, 26.5, 0, 0, 1.9, 38, .25, "需确认酸度、硬水对溶解性的影响。", "鼠李糖脂类"),
    _adjuvant("sophorolipid", "槐糖脂", "Sophorolipid", 0,
              10.5, 75, 30, 0, 0, 1.9, 35, .30, "内酯型与酸型的水溶性不同。"),
    _adjuvant("tea_saponin", "茶皂素", "Tea Saponin", 0,
              13.0, 430, 33, 0, 0, 2.4, 26, .50, "起泡明显，配制时关注泡沫。", "茶皂苷", "茶籽皂素"),
    _adjuvant("lecithin", "大豆卵磷脂", "Soy Lecithin", 0,
              7.0, 215, 36, 0, 0, 2.0, 24, .55, "可用于油相乳化，避免长期曝气。", "Lecithin", "卵磷脂"),
    _adjuvant("sucrose_ester", "蔗糖脂肪酸酯", "Sucrose Ester", 0,
              14, 90, 32.5, 0, 0, 2.1, 32, .40, "需根据取代度选择合适 HLB 牌号。", "蔗糖酯"),
    _adjuvant("trisiloxane_silwet", "聚醚改性三硅氧烷", "Polyether Trisiloxane", 0,
              12.0, 110, 21.0, 1, 1, 4.1, 42, .15, "有机硅类强铺展助剂，需确认配伍及喷雾边界。", "Silwet", "Silwet L-77", "有机硅", "三硅氧烷"),
    _adjuvant("peg_40_castor", "聚氧乙烯 40 氢化蓖麻油", "PEG-40 Hydrogenated Castor Oil", 0,
              13.0, 100, 36, 1, 1, 3.8, 30, .65, "用于油相增溶，需验证浊点。", "PEG-40 Castor", "PEG-40 HCO"),
    _adjuvant("alkyl_polyglucoside_amide", "烷基多糖苷酰胺", "Alkyl Polyglucoside Amide", 0,
              13.5, 140, 28.8, 0, 0, 2.3, 29, .40, "适合非离子复配，需确认黏度变化。", "APG Amide"),
    _adjuvant("methyl_oleate", "油酸甲酯", "Methyl Oleate", 1,
              2.0, 0, 30.8, 0, 0, 2.0, 13, 6.0, "与非离子乳化剂复配，需关注低温稳定。", "油酸甲醇酯"),
    _adjuvant("epoxidized_soybean_oil", "环氧大豆油", "Epoxidized Soybean Oil", 1,
              2.5, 0, 33, 0, 1, 2.7, 14, 5.0, "油相黏度较高，需校核均质强度。", "ESBO"),
    _adjuvant("d_limonene", "右旋柠檬烯", "D-Limonene", 1,
              1.5, 0, 26.5, 1, 0, 4.0, 32, 3.0, "注意挥发和氧化，对敏感材料需试验。", "Limonene", "柠檬烯"),
    _adjuvant("anisole", "苯甲醚", "Anisole", 1,
              3.5, 0, 34, 1, 1, 4.3, 26, 4.0, "疏水油相载体，需核查原料来源及密封材料。", "茴香醚"),
    _adjuvant("dimethyl_carbonate", "碳酸二甲酯", "Dimethyl Carbonate", 1,
              5.0, 0, 28.6, 1, 0, 3.2, 9, 5.0, "与含水连续相配伍时需核查相分离。", "DMC"),
    _adjuvant("ethyl_lactate", "乳酸乙酯", "Ethyl Lactate", 1,
              6.5, 0, 29.1, 0, 0, 1.8, 16, 5.0, "适合用作可降解共溶剂。"),
    _adjuvant("soybean_methyl_ester", "大豆脂肪酸甲酯", "Soybean Methyl Ester", 1,
              2.2, 0, 31.5, 0, 0, 2.0, 11, 6.0, "需验证低温析出和储存氧化。", "SME", "大豆油甲酯"),
    _adjuvant("chitosan", "壳聚糖", "Chitosan", 2,
              10, 0, 45, 0, 0, 1.5, 55, 1.1, "弱酸条件下溶解，可与阴离子壁材配合。", "几丁聚糖"),
    _adjuvant("sodium_lignosulfonate", "木质素磺酸钠", "Sodium Lignosulfonate", 2,
              12, 0, 44, 0, 0, 2.1, 10, 1.2, "可兼作分散剂，需确认盐浓度影响。", "木钠"),
    _adjuvant("sodium_alginate", "海藻酸钠", "Sodium Alginate", 2,
              13, 0, 48, 0, 0, 1.4, 35, 1.0, "与二价钙离子交联，硬水中注意预凝胶。", "Alginate", "褐藻酸钠"),
    _adjuvant("cmc_na", "羧甲基纤维素钠", "Sodium Carboxymethyl Cellulose", 2,
              14, 0, 52, 0, 0, 1.8, 18, .8, "需充分水合，加入阳离子组分前做配伍试验。", "CMC-Na", "羧甲基纤维素"),
    _adjuvant("gelatin_gum_arabic", "明胶/阿拉伯胶", "Gelatin and Gum Arabic", 2,
              11, 0, 43, 0, 0, 1.9, 31, 1.3, "复凝聚受酸度及复配比例影响。", "明胶阿拉伯胶"),
    _adjuvant("beeswax_stearic", "蜂蜡/硬脂酸", "Beeswax and Stearic Acid", 2,
              4.5, 0, 35, 0, 0, 1.9, 27, 1.7, "疏水缓释壁材，需控制冷却析晶。", "蜂蜡硬脂酸"),
    _adjuvant("pectin", "果胶", "Pectin", 2,
              13.8, 0, 54, 0, 0, 1.6, 38, 1.1, "凝胶条件取决于酯化程度。"),
    _adjuvant("zein", "玉米醇溶蛋白", "Zein", 2,
              6.5, 0, 39, 0, 0, 1.5, 62, 1.1, "可用水醇体系成膜，需关注水相析出。", "玉米蛋白"),
    _adjuvant("np_10", "壬基酚聚氧乙烯醚 10", "Nonylphenol Ethoxylate 10", 3,
              13.3, 50, 31.8, 2, 2, 8.6, 14, .55, "传统对照，替换时应测量乳化和润湿性能。", "NP-10", "壬基酚聚氧乙烯醚"),
    _adjuvant("xylene", "二甲苯", "Xylene", 3,
              1.0, 0, 29, 2, 1, 9.1, 9, 7.0, "传统芳烃油相对照，挥发性较高。", "Mixed Xylene"),
    _adjuvant("dmf", "N,N-二甲基甲酰胺", "N,N-Dimethylformamide", 3,
              9.0, 0, 36.8, 2, 1, 8.8, 10, 5.0, "传统极性溶剂对照，需严格管理接触暴露。", "二甲基甲酰胺"),
    _adjuvant("toluene", "甲苯", "Toluene", 3,
              1.0, 0, 28.4, 2, 1, 9.0, 8, 6.0, "传统挥发性芳烃对照。"),
    _adjuvant("op_10", "辛基酚聚氧乙烯醚 10", "Octylphenol Ethoxylate 10", 3,
              13.5, 145, 32.5, 2, 2, 8.2, 14, .55, "传统乳化对照，可比较非离子绿色替代体系。", "OP-10", "辛基酚聚氧乙烯醚"),
)}


def _token(text):
    return "".join(char for char in unicodedata.normalize("NFKC", text).casefold()
                   if not char.isspace() and char not in "-_–—/")


_ADJUVANT_INDEX = {
    _token(name): record["key"] for record in ADJUVANT_DB.values()
    for name in (record["key"], record["name_zh"], record["name_en"], *record["aliases"])
}


def get_adjuvant(name_or_key: str) -> dict | None:
    """按库编号、中英文名称或别名查询助剂，并返回独立记录。"""
    record = ADJUVANT_DB.get(_ADJUVANT_INDEX.get(_token(name_or_key))) if isinstance(name_or_key, str) else None
    return record.copy() if record is not None else None


def is_high_risk_adjuvant(name_or_key: str) -> bool:
    """检查已知助剂是否为高生态风险对照。"""
    record = get_adjuvant(name_or_key)
    return record is not None and record["eco_toxicity_tier"] == ECO_TIERS[-1]


def adjuvant_dataframe() -> pd.DataFrame:
    """返回一行一种助剂的完整目录。"""
    return pd.DataFrame(ADJUVANT_DB.values())


CROP_WETTABILITY_PROFILES = {
    "wheat_wax": {"name": "小麦强蜡质叶面", "hlb": 13.0, "surface_tension_mn_m": 26.0},
    "apple_cab_hydrophobic": {"name": "苹果/甘蓝疏水叶", "hlb": 11.0, "surface_tension_mn_m": 30.0},
    "rice_leaf_microstructure": {"name": "水稻高阻润叶", "hlb": 12.5, "surface_tension_mn_m": 23.0},
    "general_foliar": {"name": "常规叶面", "hlb": 12.0, "surface_tension_mn_m": 33.0},
}


def _finite(value, label):
    try:
        result = float(value)
    except (TypeError, ValueError, OverflowError) as error:
        raise ValueError(f"{label}必须为有限数值。") from error
    if isinstance(value, (bool, np.bool_)) or not np.isfinite(result):
        raise ValueError(f"{label}必须为有限数值。")
    return result


def recommend_green_adjuvants(
    target_crop_wettability="wheat_wax", max_eco_score=4.5, allow_silicone=True,
    category=None, replace_key=None, top_k=6,
) -> list[dict]:
    """按作物润湿目标、生态分与成本推荐助剂，可附带替代差值。"""
    profile = CROP_WETTABILITY_PROFILES.get(target_crop_wettability)
    if profile is None:
        raise ValueError("未识别目标作物的叶面润湿类型。")
    if category is not None and category not in ADJUVANT_CATEGORIES:
        raise ValueError("未识别助剂类别。")
    if not isinstance(top_k, Integral) or isinstance(top_k, bool) or top_k < 0:
        raise ValueError("推荐条数须为非负整数。")
    limit = _finite(max_eco_score, "生态分上限")
    replacement = get_adjuvant(replace_key)
    if replace_key is not None and replacement is None:
        raise ValueError(f"未识别待替换助剂：{replace_key}")
    candidates = []
    for record in ADJUVANT_DB.values():
        if record["eco_toxicity_tier"] == ECO_TIERS[-1] or record["eco_score"] > limit:
            continue
        if (category is not None and record["category"] != category) or (
            not allow_silicone and record["key"] == "trisiloxane_silwet"
        ):
            continue
        if replacement is not None and record["key"] == replacement["key"]:
            continue
        tension, eco, hlb, cost = (record[k] for k in ("surface_tension_mn_m", "eco_score", "hlb", "cost_cny_per_kg"))
        # Higher-than-target surface tension hurts wetting more than mild over-spreading.
        tension_error = tension - profile["surface_tension_mn_m"]
        score = 100 - 2.6 * max(tension_error, -.25 * tension_error) - 2.0 * abs(hlb - profile["hlb"])
        score -= 4 * eco + .12 * cost
        reason = f"{profile['name']}匹配，表面张力 {tension:g} mN/m，HLB {hlb:g}，生态分 {eco:g}。"
        differences = {}
        if replacement is not None:
            difference = tension - replacement["surface_tension_mn_m"]
            reduction = replacement["eco_score"] - eco
            score -= .75 * abs(difference) + .6 * abs(hlb - replacement["hlb"])
            differences = {"eco_score_reduction": round(reduction, 3), "tension_diff_mn_m": round(difference, 3)}
            reason += f"与 {replacement['name_zh']} 相比，生态分变化 {-reduction:+g}，表面张力差 {difference:+g} mN/m。"
        candidates.append({**record, **differences, "reason": reason, "suitability_score": round(score, 4)})
    return sorted(candidates, key=lambda row: (-row["suitability_score"], row["eco_score"], row["key"]))[:top_k]


DATA_DISCLAIMER = "本内置数据集基于公开农药制剂文献典型工艺窗口构建，仅用于算法演示与功能验证；实际研发与竞赛申报请一键导入课题组真实液滴实测数据，或在 Tab 1 测角后点击「追加写入当前配方表」完成真实干湿闭环迭代。"

_FIELD_LABELS = {
    "field_retention_pct": "田间滞留率 (%)",
    "run_id": "试验编号", "adjuvant_type": "助剂类型", "adjuvant_pct": "助剂用量 (%)",
    "oil_phase_pct": "油相比例 (%)", "shear_rpm": "剪切转速 (rpm)", "water_hardness_ppm": "水硬度 (ppm)",
    "wall_material": "壁材", "core_wall_ratio": "芯壁质量比", "surfactant_pct": "表面活性剂比例 (%)",
    "crosslink_temp_c": "交联温度 (°C)", "stir_speed_rpm": "搅拌转速 (rpm)",
    "cosolvent_pct": "共溶剂比例 (%)", "homogenize_temp_c": "均质温度 (°C)", "ph_value": "pH",
    "contact_angle_deg": "接触角 (°)", "retention_mg_cm2": "叶面滞留量 (mg/cm²)",
    "emulsion_stability_pct": "乳液稳定性 (%)", "encapsulation_eff_pct": "包封率 (%)",
    "rainfastness_pct": "耐雨水冲刷率 (%)", "eco_cost_index": "生态成本指数", "measurement_source": "数据来源",
}

_WHEAT = "wheat_wax_nanoemulsion"
_APPLE = "apple_leaf_microcapsule"
_BOTANICAL = "botanical_ew_formulation"


def _case(key, title, field, categories, ranges, primary, secondary, runs_per_category, seed):
    features = (field, *ranges)
    objectives = ("contact_angle_deg", primary, secondary, "eco_cost_index")
    specs = [{"name": field, "type": "categorical", "choices": list(categories)}]
    specs.extend({"name": name, "type": "continuous", "low": bounds[0], "high": bounds[1]}
                 for name, bounds in ranges.items())
    return {
        "key": key, "name": title, "title": title, "data_disclaimer": DATA_DISCLAIMER,
        "feature_cols": features, "feature_specs": specs, "categorical_col": field,
        "primary_retention_col": primary, "objective_cols": ("contact_angle_deg", primary, "eco_cost_index"),
        "all_objectives": objectives, "maximize": [False, True, False],
        "objective_directions": dict(zip(objectives, (False, True, True, False))),
        "field_labels": {name: _FIELD_LABELS[name] for name in ("run_id", *features, *objectives, "measurement_source", "field_retention_pct")},
        "n_runs": runs_per_category * len(categories), "runs_per_category": runs_per_category, "seed": seed,
    }


BUILTIN_CASES = {
    _WHEAT: _case(
        _WHEAT, "小麦强蜡质叶面吡唑醚菌酯纳米乳（ME）配方优化", "adjuvant_type",
        ("np_10", "op_10", "tween_80", "apg_0810", "apg_1214", "rhamnolipid", "tea_saponin", "trisiloxane_silwet"),
        {"adjuvant_pct": (.10, .95), "oil_phase_pct": (3.0, 13.0), "shear_rpm": (3500, 10000),
         "water_hardness_ppm": (25, 420)},
        "retention_mg_cm2", "emulsion_stability_pct", 4, 114,
    ),
    _APPLE: _case(
        _APPLE, "苹果/甘蓝疏水叶高效氯氟氰菊酯生物基微囊（CS）优化", "wall_material",
        ("chitosan", "sodium_alginate", "gelatin_gum_arabic", "sodium_lignosulfonate", "beeswax_stearic", "zein"),
        {"core_wall_ratio": (1.2, 4.0), "surfactant_pct": (.08, .85), "crosslink_temp_c": (24, 59),
         "stir_speed_rpm": (500, 1800)},
        "encapsulation_eff_pct", "rainfastness_pct", 5, 286,
    ),
    _BOTANICAL: _case(
        _BOTANICAL, "植物源苦参碱/印楝素绿色水乳剂（EW）润湿增效配方", "adjuvant_type",
        ("np_10", "tween_80", "apg_0810", "sophorolipid", "tea_saponin", "lecithin", "sucrose_ester"),
        {"adjuvant_pct": (.10, .95), "cosolvent_pct": (2.5, 12.0), "homogenize_temp_c": (23, 55),
         "ph_value": (4.8, 7.4)},
        "retention_mg_cm2", "emulsion_stability_pct", 4, 389,
    ),
}


def _within_window(value, optimum, width):
    return max(0.0, 1 - ((value - optimum) / width)**2)


def _eco_index(record, dosage):
    return 1.1 + .53 * record["eco_score"] + dosage * (.015 * record["cost_cny_per_kg"] + .07 * record["eco_score"])


def _simulate_wheat(params, record):
    dose = params["adjuvant_pct"]
    low_tension = (42 - record["surface_tension_mn_m"]) / 21
    dose_fit = _within_window(dose, max(.33, record["recommended_dosage_pct"]), .68)
    oil_fit = _within_window(params["oil_phase_pct"], 7.7, 7)
    shear_fit = _within_window(params["shear_rpm"], 7700, 5600)
    hardness = params["water_hardness_ppm"] / 420
    wetting = .48 * low_tension + .33 * dose_fit + .12 * oil_fit + .10 * shear_fit - .10 * hardness
    return (112 - 86 * wetting, .62 + 1.73 * wetting + .23 * oil_fit,
            69 + 11 * dose_fit + 12 * shear_fit + 8 * oil_fit - 3.0 * hardness, _eco_index(record, dose))


def _simulate_capsules(params, record):
    ratio, dose = params["core_wall_ratio"], params["surfactant_pct"]
    chemistry = {
        "chitosan": .94, "sodium_alginate": .87, "gelatin_gum_arabic": .84,
        "sodium_lignosulfonate": .66, "beeswax_stearic": .49, "zein": .71,
    }[params["wall_material"]]
    surfactant = _within_window(dose, .52, .52)
    wall_fit = _within_window(ratio, 2.3, 1.95)
    cure = _within_window(params["crosslink_temp_c"], 38, 23)
    mixing = _within_window(params["stir_speed_rpm"], 1190, 950)
    performance = .35 * chemistry + .23 * surfactant + .23 * wall_fit + .12 * cure + .07 * mixing
    return (114 - 73 * performance, 55 + 42 * performance, 45 + 48 * performance + 4 * cure,
            _eco_index(record, 2.5 / ratio) + .68 * dose)


def _simulate_botanical(params, record):
    dose = params["adjuvant_pct"]
    tension = (44 - record["surface_tension_mn_m"]) / 21
    dose_fit = _within_window(dose, max(.35, record["recommended_dosage_pct"]), .68)
    solvent = _within_window(params["cosolvent_pct"], 6.8, 6.7)
    temperature = _within_window(params["homogenize_temp_c"], 37, 23)
    ph = _within_window(params["ph_value"], 6.1, 1.65)
    wetting = .43 * tension + .30 * dose_fit + .12 * solvent + .08 * temperature + .10 * ph
    return (110 - 84 * wetting, .53 + 1.79 * wetting + .23 * solvent,
            66 + 10 * dose_fit + 9 * solvent + 7 * temperature + 7 * ph,
            _eco_index(record, dose) + .065 * params["cosolvent_pct"])


_SIMULATORS = {_WHEAT: _simulate_wheat, _APPLE: _simulate_capsules, _BOTANICAL: _simulate_botanical}


def _case_meta(case_key):
    if case_key not in BUILTIN_CASES:
        raise ValueError(f"未知配方案例：{case_key}")
    return deepcopy(BUILTIN_CASES[case_key])


def _generate_case(meta):
    rng = np.random.default_rng(meta["seed"])
    total = meta["n_runs"]
    category_spec, *continuous = meta["feature_specs"]
    repetitions = meta["runs_per_category"]
    columns = {category_spec["name"]: np.repeat(category_spec["choices"], repetitions)}
    for spec in continuous:
        name, lo, hi = spec["name"], spec["low"], spec["high"]
        if name in ("adjuvant_pct", "surfactant_pct"):
            fraction = np.tile(np.linspace(.12, .91, repetitions), len(category_spec["choices"]))
        else:
            fraction = (rng.permutation(total) + rng.uniform(.12, .88, total)) / total
        columns[name] = np.round(lo + fraction * (hi - lo), 0 if name.endswith(("_rpm", "_ppm")) else 3)
    frame = pd.DataFrame(columns)
    goals = meta["all_objectives"]
    generator = _SIMULATORS[meta["key"]]
    responses = [
        generator(params, ADJUVANT_DB[params[meta["categorical_col"]]])
        for params in frame.to_dict("records")
    ]
    noisy = np.array(responses) + rng.normal(0, [.8, .55 if meta["key"] == _APPLE else .018, .5, .035], (total, 4))
    frame[list(goals)] = np.round(noisy, 4)
    frame = frame.iloc[rng.permutation(total)].reset_index(drop=True)
    frame.insert(0, "run_id", np.arange(1, total + 1))
    frame["measurement_source"] = "内置演示数据"
    return frame


def load_builtin_dataset(case_key: str) -> tuple[pd.DataFrame, dict]:
    """生成指定案例的可复现试验表，并返回独立的配置与数据来源。"""
    meta = _case_meta(case_key)
    frame = _generate_case(meta)
    frame.attrs.update(data_disclaimer=DATA_DISCLAIMER, case_name=meta["name"])
    return frame, meta


def generate_excel_template(case_key: str = _WHEAT) -> bytes:
    """生成包含示例试验和填写说明的双工作表 Excel 模板。"""
    frame, meta = load_builtin_dataset(case_key)
    frame["field_retention_pct"] = None
    columns = (*meta["feature_cols"], *meta["all_objectives"], "field_retention_pct")
    instructions = [("案例", meta["title"], meta["data_disclaimer"])]
    for spec in meta["feature_specs"]:
        name = spec["name"]
        limits = ("、".join(spec["choices"]) if spec["type"] == "categorical"
                  else f"演示设计范围 {spec['low']:g} 至 {spec['high']:g}")
        instructions.append((name, meta["field_labels"][name], limits))
    for key in meta["all_objectives"]:
        directions = "最大化" if meta["objective_directions"][key] else "最小化"
        limit = "，大于 0 且小于 180" if key == "contact_angle_deg" else ""
        instructions.append((key, meta["field_labels"][key], f"必填数值，{directions}{limit}"))
    instructions.append(("field_retention_pct", _FIELD_LABELS["field_retention_pct"], "选填，大于 0 且不超过 100"))
    guidance = pd.DataFrame(instructions, columns=["字段", "含义", "填写要求"])
    with BytesIO() as buffer:
        with pd.ExcelWriter(buffer, engine="openpyxl") as writer:
            frame.loc[:2, list(columns)].to_excel(writer, sheet_name="实验数据", index=False)
            guidance.to_excel(writer, sheet_name="填写说明", index=False)
        return buffer.getvalue()


_DECIMAL = re.compile(r"[+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?")


def safe_csv_cell(value):
    """只中和公式前缀。引用、逗号与换行交由 csv.writer 处理。"""
    if not isinstance(value, str):
        return value
    text = unicodedata.normalize("NFKC", value.lstrip("'"))
    prefix = text.lstrip(" \t\r\n\v\f\ufeff")
    if text.startswith(("\t", "\r", "\n")) or (
        prefix.startswith(("=", "+", "-", "@")) and
        not _DECIMAL.fullmatch(text)
    ):
        return "'" + value
    return value


def _source_content(source):
    if isinstance(source, (str, Path)):
        path = Path(source)
        return path.read_bytes(), path.suffix.casefold()
    if not callable(getattr(source, "read", None)):
        raise ValueError("请提供 XLSX 或 CSV 文件路径或可读取的文件对象。")
    suffix = Path(str(getattr(source, "name", ""))).suffix.casefold()
    if getattr(source, "seekable", lambda: False)():
        position = source.tell()
        try:
            source.seek(0)
            return source.read(), suffix
        finally:
            source.seek(position)
    return source.read(), suffix


def _read_rows(content, suffix):
    if not content:
        raise ValueError("导入文件为空。")
    if suffix and suffix not in (".xlsx", ".csv"):
        raise ValueError("仅支持 XLSX 和 CSV 实验数据文件。")
    if suffix == ".xlsx" or (not suffix and isinstance(content, bytes) and content.startswith(b"PK")):
        if not isinstance(content, bytes):
            raise ValueError("请以二进制方式读取 XLSX 文件。")
        workbook = load_workbook(BytesIO(content), read_only=True, data_only=True)
        try:
            sheet = workbook["实验数据"] if "实验数据" in workbook.sheetnames else workbook.worksheets[0]
            rows = list(sheet.iter_rows(values_only=True))
        finally:
            workbook.close()
        populated = [index for row in rows for index, value in enumerate(row) if not _empty(value)]
        width = max(populated, default=-1) + 1
        return [row[:width] for row in rows]
    if isinstance(content, bytes):
        try:
            content = content.decode("utf-8-sig")
        except UnicodeDecodeError:
            content = content.decode("gb18030")
    content = content.removeprefix("\ufeff")
    return list(csv.reader(StringIO(content), strict=True))


def _empty(value):
    return value is None or (isinstance(value, str) and not value.strip())


def _frame_from_rows(rows):
    rows = [row for row in rows if any(not _empty(value) for value in row)]
    if len(rows) < 2:
        raise ValueError("实验数据表为空，请填写表头与至少一条试验记录。")
    if any(_empty(value) for value in rows[0]):
        raise ValueError("实验数据表含空白列名。")
    labels = {_token(name): name for name in _FIELD_LABELS}
    labels.update({_token(label): name for name, label in _FIELD_LABELS.items()})
    names = [str(value).strip() for value in rows[0]]
    columns = [labels.get(_token(name), name) for name in names]
    if len({_token(name) for name in columns}) != len(columns):
        raise ValueError("实验数据表包含重复列。")
    if any(len(row) != len(columns) for row in rows[1:]):
        raise ValueError("实验数据行的字段数与表头不一致。")
    # Preserve blank Excel cells as None until optional fields have been validated.
    return pd.DataFrame(rows[1:], columns=columns, dtype=object)


def _identify_case(columns):
    available = set(columns)
    matches = [key for key, case in BUILTIN_CASES.items() if set(case["feature_cols"]).issubset(available)]
    if len(matches) != 1:
        raise ValueError("无法从表头唯一识别案例，请指定案例并核对配方特征列。")
    return matches[0]


def _canonical_category(value):
    if not isinstance(value, str) or not value.strip():
        raise ValueError("助剂或壁材分类值须为非空文本。")
    record = get_adjuvant(value)
    return record["key"] if record else value.strip()


def _validate_column(frame, name, label):
    if frame[name].map(lambda value: isinstance(value, (bool, np.bool_))).any():
        raise ValueError(f"{label}必须为有限数值。")
    column = pd.to_numeric(frame[name], errors="coerce").to_numpy(dtype=float)
    if not np.isfinite(column).all():
        raise ValueError(f"{label}含缺失值或非有限数值。")
    _validate_range(column, name, label)
    frame[name] = column


def _validate_range(values, name, label):
    boundaries = {"contact_angle_deg": (0, 180), "ph_value": (0, 14)}
    lower, upper = boundaries.get(name, (0, 100 if name.endswith("_pct") else np.inf))
    values = np.asarray(values)
    valid = (values > lower) & (values < upper) if name == "contact_angle_deg" else (
        (values >= lower) & (values <= upper)
    )
    if not valid.all():
        if name == "contact_angle_deg":
            raise ValueError("接触角必须大于 0° 且小于 180°。")
        scope = "为非负数" if upper == np.inf else f"在 {lower:g} 至 {upper:g} 之间"
        raise ValueError(f"{label}必须{scope}。")


def load_user_dataset(source, case_key: str | None = None) -> tuple[pd.DataFrame, dict]:
    """导入 XLSX 或 UTF-8/GB18030 CSV，标准化助剂并校验实验列。"""
    try:
        content, suffix = _source_content(source)
        rows = _read_rows(content, suffix)
    except (OSError, csv.Error, UnicodeError, BadZipFile, InvalidFileException, ParseError, KeyError) as error:
        raise ValueError("无法读取实验数据文件，请检查文件内容、编码和格式。") from error
    frame = _frame_from_rows(rows)
    meta = _case_meta(case_key if case_key is not None else _identify_case(frame.columns))
    required = (*meta["feature_cols"], *meta["all_objectives"])
    missing = [name for name in required if name not in frame]
    if missing:
        raise ValueError(f"实验数据缺失必填列：{', '.join(missing)}")
    for spec in meta["feature_specs"]:
        name = spec["name"]
        if spec["type"] == "categorical":
            frame[name] = frame[name].map(_canonical_category)
            spec["choices"] = list(dict.fromkeys([*spec["choices"], *frame[name]]))
        else:
            _validate_column(frame, name, meta["field_labels"][name])
            spec["low"] = min(spec["low"], float(frame[name].min()))
            spec["high"] = max(spec["high"], float(frame[name].max()))
    for name in meta["all_objectives"]:
        _validate_column(frame, name, meta["field_labels"][name])
    if "field_retention_pct" in frame:
        frame["field_retention_pct"] = frame["field_retention_pct"].map(validate_field_retention).astype(float)
    if "run_id" in frame:
        _validate_column(frame, "run_id", _FIELD_LABELS["run_id"])
        ids = frame["run_id"].to_numpy()
        if np.any((ids != np.floor(ids)) | (ids < 1) | (ids >= 2**53)) or not frame["run_id"].is_unique:
            raise ValueError("试验编号须为不重复的正整数。")
        frame["run_id"] = ids.astype(np.int64)
    else:
        frame.insert(0, "run_id", np.arange(1, len(frame) + 1))
    if "measurement_source" not in frame:
        frame["measurement_source"] = "用户导入实验数据"
    meta["data_disclaimer"] = "数据来自本次导入的实验表。"
    meta["n_runs"] = len(frame)
    frame.attrs.update(data_disclaimer=meta["data_disclaimer"], case_name=meta["name"])
    return frame, meta


def validate_field_retention(value):
    if _empty(value):
        return None
    if isinstance(value, str) and not _DECIMAL.fullmatch(value.strip()):
        raise ValueError("田间滞留率必须为有限数值。")
    number = _finite(value, "田间滞留率")
    if not 0 < number <= 100:
        raise ValueError("田间滞留率须大于 0 且不超过 100%。")
    return number


def _estimated_eco(meta, row):
    key = meta["key"]
    record = get_adjuvant(row[meta["categorical_col"]])
    if record is None:
        # Uncatalogued laboratory materials use the median catalogued material in the case.
        choices = BUILTIN_CASES[key]["feature_specs"][0]["choices"]
        record = {name: np.median([ADJUVANT_DB[choice][name] for choice in choices])
                  for name in ("eco_score", "cost_cny_per_kg")}
    if key == _APPLE:
        return _eco_index(record, 2.5 / row["core_wall_ratio"]) + .68 * row["surfactant_pct"]
    return _eco_index(record, row["adjuvant_pct"]) + .065 * row.get("cosolvent_pct", 0)


def append_measured_sample(
    df: pd.DataFrame, meta: dict, params_dict: dict, measured_angle_deg: float,
    retention_or_stability: float | None = None, eco_cost_index: float | None = None,
    perspective_mode: str | None = None, allow_estimated: bool = True,
) -> pd.DataFrame:
    """将实测接触角回写为新试验行，并注明每个估算目标的数据来源。"""
    if perspective_mode == "TOP_DOWN_FALLBACK":
        raise ValueError("当前为顶视图或大俯角铺展参考，不能将接触角写入配方表。")
    angle = _finite(measured_angle_deg, "实测接触角")
    _validate_range(angle, "contact_angle_deg", "实测接触角")
    if not isinstance(params_dict, dict):
        raise ValueError("回写样本须提供配方参数字典。")
    missing = set(meta["feature_cols"]).difference(params_dict)
    if missing:
        raise ValueError(f"回写样本缺失配方参数：{', '.join(sorted(missing))}")
    row = {}
    for spec in meta["feature_specs"]:
        name = spec["name"]
        if spec["type"] == "categorical":
            value = _canonical_category(params_dict[name])
            if value not in spec["choices"]:
                raise ValueError(f"{meta['field_labels'][name]}不在当前案例的可用分类中：{value}")
        else:
            value = _finite(params_dict[name], meta["field_labels"][name])
            if not spec["low"] <= value <= spec["high"]:
                raise ValueError(f"{meta['field_labels'][name]}超出当前配方设计范围。")
            _validate_range(value, name, meta["field_labels"][name])
        row[name] = value

    primary = meta["primary_retention_col"]
    capsule = primary == "encapsulation_eff_pct"
    # Cassie–Baxter: cos(theta) = f_s (cos(theta_Y) + 1) - 1.
    intrinsic = np.deg2rad(35 if capsule else 28)
    fraction = float(np.clip((1 + np.cos(np.deg2rad(angle))) / (1 + np.cos(intrinsic)), 0, 1))
    row["contact_angle_deg"] = angle
    secondary = "rainfastness_pct" if capsule else "emulsion_stability_pct"
    row[secondary] = (48 + 47 * fraction) if capsule else (70 + 27 * fraction)
    estimates = [meta["field_labels"][secondary]]
    if "field_retention_pct" in params_dict:
        row["field_retention_pct"] = validate_field_retention(params_dict["field_retention_pct"])
    if not allow_estimated:
        if secondary not in params_dict or retention_or_stability is None or eco_cost_index is None:
            raise ValueError("已禁用估算，请提供实测主性能、次性能和生态成本指数。")
        row[secondary] = _finite(params_dict[secondary], meta["field_labels"][secondary])
        _validate_range(row[secondary], secondary, meta["field_labels"][secondary])
        estimates.clear()
    if retention_or_stability is None:
        row[primary] = (57 + 40 * fraction) if capsule else (.42 + 2.12 * fraction)
        estimates.append(meta["field_labels"][primary])
    else:
        row[primary] = _finite(retention_or_stability, meta["field_labels"][primary])
        _validate_range(row[primary], primary, meta["field_labels"][primary])
    if eco_cost_index is None:
        row["eco_cost_index"] = _estimated_eco(meta, row)
        estimates.append("生态成本指数")
    else:
        row["eco_cost_index"] = _finite(eco_cost_index, "生态成本指数")
        _validate_range(row["eco_cost_index"], "eco_cost_index", "生态成本指数")

    history = df.copy(deep=True)
    if "run_id" not in history:
        history.insert(0, "run_id", np.arange(1, len(history) + 1))
    row["run_id"] = int(history["run_id"].max()) + 1 if len(history) else 1
    row["measurement_source"] = "Tab 1 实测接触角。" + ("、".join(estimates) + "为估算值。" if estimates else "")
    appended = pd.concat([history, pd.DataFrame([row])], ignore_index=True)
    appended.attrs = deepcopy(df.attrs)
    return appended
