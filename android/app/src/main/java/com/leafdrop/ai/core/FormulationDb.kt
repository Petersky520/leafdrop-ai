package com.leafdrop.ai.core

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.round

val ADJUVANT_CATEGORIES = listOf("绿色表面活性剂", "生物基油相溶剂", "天然缓释壁材", "传统高风险对照")
val ECO_TIERS = listOf("低毒绿标", "中等关注", "高生态风险")
val BIODEGRADABILITY_LEVELS = listOf("易生物降解", "部分降解", "难降解")
val ADJUVANT_DESCRIPTORS = listOf("hlb", "surface_tension_mn_m", "cmc_mg_l", "eco_score")

private fun adjuvant(
    key: String, nameZh: String, nameEn: String, category: Int,
    hlb: Double, cmc: Double, tension: Double, tier: Int, biodegradability: Int,
    score: Double, cost: Double, dose: Double, notes: String, vararg aliases: String,
) = Adjuvant(
    key, nameZh, nameEn, ADJUVANT_CATEGORIES[category], hlb, cmc, tension,
    ECO_TIERS[tier], BIODEGRADABILITY_LEVELS[biodegradability], score, cost, dose, notes, aliases.toList(),
)

// 油相和壁材的 HLB 为配伍参考值，CMC 为 0 表示不适用。
val ADJUVANT_DB: Map<String, Adjuvant> = listOf(
    adjuvant("apg_0810", "烷基糖苷 C8–C10", "Alkyl Polyglucoside C8-C10", 0,
        14.5, 780.0, 28.5, 0, 0, 1.8, 17.0, 0.4, "耐硬水，可与油酸甲酯复配。", "APG-0810", "烷基糖苷0810",
    ),
    adjuvant("apg_1214", "烷基糖苷 C12–C14", "Alkyl Polyglucoside C12-C14", 0,
        12.8, 170.0, 27.7, 0, 0, 1.7, 19.0, 0.35, "低泡体系需验证消泡兼容性。", "APG-1214", "烷基糖苷1214",
    ),
    adjuvant("tween_80", "吐温 80", "Tween 80", 0,
        15.0, 13.0, 40.0, 0, 0, 2.6, 19.0, 0.55, "适合制备水包油乳液。", "Polysorbate 80", "聚山梨酯80", "T-80",
    ),
    adjuvant("span_80", "司盘 80", "Span 80", 0,
        4.3, 0.0, 34.0, 0, 0, 2.7, 17.0, 0.5, "低 HLB，常与高 HLB 乳化剂复配。", "Sorbitan Monooleate", "山梨坦单油酸酯",
    ),
    adjuvant("rhamnolipid", "鼠李糖脂", "Rhamnolipid", 0,
        12.0, 85.0, 26.5, 0, 0, 1.9, 38.0, 0.25, "需确认酸度、硬水对溶解性的影响。", "鼠李糖脂类",
    ),
    adjuvant("sophorolipid", "槐糖脂", "Sophorolipid", 0,
        10.5, 75.0, 30.0, 0, 0, 1.9, 35.0, 0.3, "内酯型与酸型的水溶性不同。",
    ),
    adjuvant("tea_saponin", "茶皂素", "Tea Saponin", 0,
        13.0, 430.0, 33.0, 0, 0, 2.4, 26.0, 0.5, "起泡明显，配制时关注泡沫。", "茶皂苷", "茶籽皂素",
    ),
    adjuvant("lecithin", "大豆卵磷脂", "Soy Lecithin", 0,
        7.0, 215.0, 36.0, 0, 0, 2.0, 24.0, 0.55, "可用于油相乳化，避免长期曝气。", "Lecithin", "卵磷脂",
    ),
    adjuvant("sucrose_ester", "蔗糖脂肪酸酯", "Sucrose Ester", 0,
        14.0, 90.0, 32.5, 0, 0, 2.1, 32.0, 0.4, "需根据取代度选择合适 HLB 牌号。", "蔗糖酯",
    ),
    adjuvant("trisiloxane_silwet", "聚醚改性三硅氧烷", "Polyether Trisiloxane", 0,
        12.0, 110.0, 21.0, 1, 1, 4.1, 42.0, 0.15, "有机硅类强铺展助剂，需确认配伍及喷雾边界。", "Silwet", "Silwet L-77", "有机硅", "三硅氧烷",
    ),
    adjuvant("peg_40_castor", "聚氧乙烯 40 氢化蓖麻油", "PEG-40 Hydrogenated Castor Oil", 0,
        13.0, 100.0, 36.0, 1, 1, 3.8, 30.0, 0.65, "用于油相增溶，需验证浊点。", "PEG-40 Castor", "PEG-40 HCO",
    ),
    adjuvant("alkyl_polyglucoside_amide", "烷基多糖苷酰胺", "Alkyl Polyglucoside Amide", 0,
        13.5, 140.0, 28.8, 0, 0, 2.3, 29.0, 0.4, "适合非离子复配，需确认黏度变化。", "APG Amide",
    ),
    adjuvant("methyl_oleate", "油酸甲酯", "Methyl Oleate", 1,
        2.0, 0.0, 30.8, 0, 0, 2.0, 13.0, 6.0, "与非离子乳化剂复配，需关注低温稳定。", "油酸甲醇酯",
    ),
    adjuvant("epoxidized_soybean_oil", "环氧大豆油", "Epoxidized Soybean Oil", 1,
        2.5, 0.0, 33.0, 0, 1, 2.7, 14.0, 5.0, "油相黏度较高，需校核均质强度。", "ESBO",
    ),
    adjuvant("d_limonene", "右旋柠檬烯", "D-Limonene", 1,
        1.5, 0.0, 26.5, 1, 0, 4.0, 32.0, 3.0, "注意挥发和氧化，对敏感材料需试验。", "Limonene", "柠檬烯",
    ),
    adjuvant("anisole", "苯甲醚", "Anisole", 1,
        3.5, 0.0, 34.0, 1, 1, 4.3, 26.0, 4.0, "疏水油相载体，需核查原料来源及密封材料。", "茴香醚",
    ),
    adjuvant("dimethyl_carbonate", "碳酸二甲酯", "Dimethyl Carbonate", 1,
        5.0, 0.0, 28.6, 1, 0, 3.2, 9.0, 5.0, "与含水连续相配伍时需核查相分离。", "DMC",
    ),
    adjuvant("ethyl_lactate", "乳酸乙酯", "Ethyl Lactate", 1,
        6.5, 0.0, 29.1, 0, 0, 1.8, 16.0, 5.0, "适合用作可降解共溶剂。",
    ),
    adjuvant("soybean_methyl_ester", "大豆脂肪酸甲酯", "Soybean Methyl Ester", 1,
        2.2, 0.0, 31.5, 0, 0, 2.0, 11.0, 6.0, "需验证低温析出和储存氧化。", "SME", "大豆油甲酯",
    ),
    adjuvant("chitosan", "壳聚糖", "Chitosan", 2,
        10.0, 0.0, 45.0, 0, 0, 1.5, 55.0, 1.1, "弱酸条件下溶解，可与阴离子壁材配合。", "几丁聚糖",
    ),
    adjuvant("sodium_lignosulfonate", "木质素磺酸钠", "Sodium Lignosulfonate", 2,
        12.0, 0.0, 44.0, 0, 0, 2.1, 10.0, 1.2, "可兼作分散剂，需确认盐浓度影响。", "木钠",
    ),
    adjuvant("sodium_alginate", "海藻酸钠", "Sodium Alginate", 2,
        13.0, 0.0, 48.0, 0, 0, 1.4, 35.0, 1.0, "与二价钙离子交联，硬水中注意预凝胶。", "Alginate", "褐藻酸钠",
    ),
    adjuvant("cmc_na", "羧甲基纤维素钠", "Sodium Carboxymethyl Cellulose", 2,
        14.0, 0.0, 52.0, 0, 0, 1.8, 18.0, 0.8, "需充分水合，加入阳离子组分前做配伍试验。", "CMC-Na", "羧甲基纤维素",
    ),
    adjuvant("gelatin_gum_arabic", "明胶/阿拉伯胶", "Gelatin and Gum Arabic", 2,
        11.0, 0.0, 43.0, 0, 0, 1.9, 31.0, 1.3, "复凝聚受酸度及复配比例影响。", "明胶阿拉伯胶",
    ),
    adjuvant("beeswax_stearic", "蜂蜡/硬脂酸", "Beeswax and Stearic Acid", 2,
        4.5, 0.0, 35.0, 0, 0, 1.9, 27.0, 1.7, "疏水缓释壁材，需控制冷却析晶。", "蜂蜡硬脂酸",
    ),
    adjuvant("pectin", "果胶", "Pectin", 2,
        13.8, 0.0, 54.0, 0, 0, 1.6, 38.0, 1.1, "凝胶条件取决于酯化程度。",
    ),
    adjuvant("zein", "玉米醇溶蛋白", "Zein", 2,
        6.5, 0.0, 39.0, 0, 0, 1.5, 62.0, 1.1, "可用水醇体系成膜，需关注水相析出。", "玉米蛋白",
    ),
    adjuvant("np_10", "壬基酚聚氧乙烯醚 10", "Nonylphenol Ethoxylate 10", 3,
        13.3, 50.0, 31.8, 2, 2, 8.6, 14.0, 0.55, "传统对照，替换时应测量乳化和润湿性能。", "NP-10", "壬基酚聚氧乙烯醚",
    ),
    adjuvant("xylene", "二甲苯", "Xylene", 3,
        1.0, 0.0, 29.0, 2, 1, 9.1, 9.0, 7.0, "传统芳烃油相对照，挥发性较高。", "Mixed Xylene",
    ),
    adjuvant("dmf", "N,N-二甲基甲酰胺", "N,N-Dimethylformamide", 3,
        9.0, 0.0, 36.8, 2, 1, 8.8, 10.0, 5.0, "传统极性溶剂对照，需严格管理接触暴露。", "二甲基甲酰胺",
    ),
    adjuvant("toluene", "甲苯", "Toluene", 3,
        1.0, 0.0, 28.4, 2, 1, 9.0, 8.0, 6.0, "传统挥发性芳烃对照。",
    ),
    adjuvant("op_10", "辛基酚聚氧乙烯醚 10", "Octylphenol Ethoxylate 10", 3,
        13.5, 145.0, 32.5, 2, 2, 8.2, 14.0, 0.55, "传统乳化对照，可比较非离子绿色替代体系。", "OP-10", "辛基酚聚氧乙烯醚",
    ),
).associateBy { it.key }

val CROP_WETTABILITY_PROFILES = mapOf(
    "wheat_wax" to CropWettabilityProfile("小麦强蜡质叶面", 13.0, 26.0),
    "apple_cab_hydrophobic" to CropWettabilityProfile("苹果/甘蓝疏水叶", 11.0, 30.0),
    "rice_leaf_microstructure" to CropWettabilityProfile("水稻高阻润叶", 12.5, 23.0),
    "general_foliar" to CropWettabilityProfile("常规叶面", 12.0, 33.0),
)

const val DATA_DISCLAIMER = "本内置数据集基于公开农药制剂文献典型工艺窗口构建，仅用于算法演示与功能验证；实际研发与竞赛申报请一键导入课题组真实液滴实测数据，或在 Tab 1 测角后点击「追加写入当前配方表」完成真实干湿闭环迭代。"

private val FIELD_LABELS = mapOf(
    "run_id" to "试验编号",
    "adjuvant_type" to "助剂类型",
    "adjuvant_pct" to "助剂用量 (%)",
    "oil_phase_pct" to "油相比例 (%)",
    "shear_rpm" to "剪切转速 (rpm)",
    "water_hardness_ppm" to "水硬度 (ppm)",
    "wall_material" to "壁材",
    "core_wall_ratio" to "芯壁质量比",
    "surfactant_pct" to "表面活性剂比例 (%)",
    "crosslink_temp_c" to "交联温度 (°C)",
    "stir_speed_rpm" to "搅拌转速 (rpm)",
    "cosolvent_pct" to "共溶剂比例 (%)",
    "homogenize_temp_c" to "均质温度 (°C)",
    "ph_value" to "pH",
    "contact_angle_deg" to "接触角 (°)",
    "retention_mg_cm2" to "叶面滞留量 (mg/cm²)",
    "emulsion_stability_pct" to "乳液稳定性 (%)",
    "encapsulation_eff_pct" to "包封率 (%)",
    "rainfastness_pct" to "耐雨水冲刷率 (%)",
    "eco_cost_index" to "生态成本指数",
    "measurement_source" to "数据来源",
)

private const val WHEAT = "wheat_wax_nanoemulsion"
private const val APPLE = "apple_leaf_microcapsule"
private const val BOTANICAL = "botanical_ew_formulation"
private const val CONTACT_ANGLE = "contact_angle_deg"
private const val ECO_COST = "eco_cost_index"
private const val RUN_ID = "run_id"
private const val MEASUREMENT_SOURCE = "measurement_source"
private const val MAX_EXACT_RUN_ID = 9_007_199_254_740_992L
private const val IMPORTED_SOURCE = "用户导入实验数据"

private fun token(text: String) = Normalizer.normalize(text, Normalizer.Form.NFKC)
    .lowercase(Locale.ROOT)
    .filterNot { it.isWhitespace() || it in "-_–—/" }

private val adjuvantIndex = buildMap {
    for (record in ADJUVANT_DB.values) {
        for (name in listOf(record.key, record.nameZh, record.nameEn) + record.aliases) {
            put(token(name), record)
        }
    }
}

fun getAdjuvant(nameOrKey: String?): Adjuvant? = nameOrKey?.let { adjuvantIndex[token(it)] }

fun isHighRiskAdjuvant(nameOrKey: String?): Boolean = getAdjuvant(nameOrKey)?.ecoToxicityTier == ECO_TIERS.last()

fun recommendGreenAdjuvants(
    targetCropWettability: String = "wheat_wax",
    maxEcoScore: Double = 4.5,
    allowSilicone: Boolean = true,
    category: String? = null,
    replaceKey: String? = null,
    topK: Int = 6,
): List<AdjuvantRecommendation> {
    val profile = requireNotNull(CROP_WETTABILITY_PROFILES[targetCropWettability]) { "未识别目标作物的叶面润湿类型。" }
    require(category == null || category in ADJUVANT_CATEGORIES) { "未识别助剂类别。" }
    require(topK >= 0) { "推荐条数须为非负整数。" }
    require(maxEcoScore.isFinite()) { "生态分上限必须为有限数值。" }
    val replacement = replaceKey?.let { requireNotNull(getAdjuvant(it)) { "未识别待替换助剂：$it" } }
    return ADJUVANT_DB.values.asSequence()
        .filter { record ->
            record.ecoToxicityTier != ECO_TIERS.last() && record.ecoScore <= maxEcoScore &&
                (category == null || record.category == category) &&
                (allowSilicone || record.key != "trisiloxane_silwet") && record.key != replacement?.key
        }
        .map { record ->
            val tension = record.surfaceTensionMnM
            val tensionError = tension - profile.surfaceTensionMnM
            var score = 100 - 2.6 * maxOf(tensionError, -0.25 * tensionError) - 2.0 * abs(record.hlb - profile.hlb)
            score -= 4 * record.ecoScore + 0.12 * record.costCnyPerKg
            var reason = "${profile.name}匹配，表面张力 ${plainNumber(tension)} mN/m，" +
                "HLB ${plainNumber(record.hlb)}，生态分 ${plainNumber(record.ecoScore)}。"
            val reduction = replacement?.let { roundTo(it.ecoScore - record.ecoScore, 1000.0) }
            val difference = replacement?.let { roundTo(tension - it.surfaceTensionMnM, 1000.0) }
            if (replacement != null && reduction != null && difference != null) {
                score -= 0.75 * abs(tension - replacement.surfaceTensionMnM) + 0.6 * abs(record.hlb - replacement.hlb)
                reason += "与 ${replacement.nameZh} 相比，生态分变化 ${signedNumber(-reduction)}，" +
                    "表面张力差 ${signedNumber(difference)} mN/m。"
            }
            AdjuvantRecommendation(record, roundTo(score, 10000.0), reason, reduction, difference)
        }
        .sortedWith(compareByDescending<AdjuvantRecommendation> { it.suitabilityScore }
            .thenBy { it.adjuvant.ecoScore }.thenBy { it.adjuvant.key })
        .take(topK)
        .toList()
}

private fun roundTo(value: Double, scale: Double): Double = round(value * scale) / scale

private fun plainNumber(number: Double) = number.toString().removeSuffix(".0")

private fun signedNumber(number: Double): String = (if (number.toRawBits() >= 0) "+" else "") + plainNumber(number)

private fun formulationCase(
    key: String,
    title: String,
    categoricalCol: String,
    choices: List<String>,
    continuous: List<FeatureSpec.Continuous>,
    primary: String,
    secondary: String,
    runsPerCategory: Int,
    seed: Int,
): FormulationCase {
    val specs = listOf(FeatureSpec.Categorical(categoricalCol, choices)) + continuous
    val objectives = listOf(CONTACT_ANGLE, primary, secondary, ECO_COST)
    val columns = listOf(RUN_ID) + specs.map { it.name } + objectives + MEASUREMENT_SOURCE
    return FormulationCase(
        key = key,
        title = title,
        dataDisclaimer = DATA_DISCLAIMER,
        featureSpecs = specs,
        categoricalCol = categoricalCol,
        primaryRetentionCol = primary,
        objectiveCols = listOf(CONTACT_ANGLE, primary, ECO_COST),
        allObjectives = objectives,
        maximize = listOf(false, true, false),
        objectiveDirections = objectives.zip(listOf(false, true, true, false)).toMap(),
        fieldLabels = columns.associateWith { FIELD_LABELS.getValue(it) },
        nRuns = runsPerCategory * choices.size,
        runsPerCategory = runsPerCategory,
        seed = seed,
    )
}

val BUILTIN_CASES: Map<String, FormulationCase> = listOf(
    formulationCase(
        WHEAT, "小麦强蜡质叶面吡唑醚菌酯纳米乳（ME）配方优化", "adjuvant_type",
        listOf("np_10", "op_10", "tween_80", "apg_0810", "apg_1214", "rhamnolipid", "tea_saponin", "trisiloxane_silwet"),
        listOf(
            FeatureSpec.Continuous("adjuvant_pct", 0.10, 0.95),
            FeatureSpec.Continuous("oil_phase_pct", 3.0, 13.0),
            FeatureSpec.Continuous("shear_rpm", 3500.0, 10000.0),
            FeatureSpec.Continuous("water_hardness_ppm", 25.0, 420.0),
        ),
        "retention_mg_cm2", "emulsion_stability_pct", 4, 114,
    ),
    formulationCase(
        APPLE, "苹果/甘蓝疏水叶高效氯氟氰菊酯生物基微囊（CS）优化", "wall_material",
        listOf("chitosan", "sodium_alginate", "gelatin_gum_arabic", "sodium_lignosulfonate", "beeswax_stearic", "zein"),
        listOf(
            FeatureSpec.Continuous("core_wall_ratio", 1.2, 4.0),
            FeatureSpec.Continuous("surfactant_pct", 0.08, 0.85),
            FeatureSpec.Continuous("crosslink_temp_c", 24.0, 59.0),
            FeatureSpec.Continuous("stir_speed_rpm", 500.0, 1800.0),
        ),
        "encapsulation_eff_pct", "rainfastness_pct", 5, 286,
    ),
    formulationCase(
        BOTANICAL, "植物源苦参碱/印楝素绿色水乳剂（EW）润湿增效配方", "adjuvant_type",
        listOf("np_10", "tween_80", "apg_0810", "sophorolipid", "tea_saponin", "lecithin", "sucrose_ester"),
        listOf(
            FeatureSpec.Continuous("adjuvant_pct", 0.10, 0.95),
            FeatureSpec.Continuous("cosolvent_pct", 2.5, 12.0),
            FeatureSpec.Continuous("homogenize_temp_c", 23.0, 55.0),
            FeatureSpec.Continuous("ph_value", 4.8, 7.4),
        ),
        "retention_mg_cm2", "emulsion_stability_pct", 4, 389,
    ),
).associateBy { it.key }

private fun caseMetadata(caseKey: String): FormulationCase =
    requireNotNull(BUILTIN_CASES[caseKey]) { "未知配方案例：$caseKey" }

private fun withinWindow(value: Double, optimum: Double, width: Double): Double {
    val scaled = (value - optimum) / width
    return maxOf(0.0, 1 - scaled * scaled)
}

private fun ecoIndex(ecoScore: Double, cost: Double, dosage: Double): Double =
    1.1 + 0.53 * ecoScore + dosage * (0.015 * cost + 0.07 * ecoScore)

private fun simulateWheat(params: Map<String, Any>, record: Adjuvant): DoubleArray {
    val dose = params.number("adjuvant_pct")
    val lowTension = (42 - record.surfaceTensionMnM) / 21
    val doseFit = withinWindow(dose, maxOf(0.33, record.recommendedDosagePct), 0.68)
    val oilFit = withinWindow(params.number("oil_phase_pct"), 7.7, 7.0)
    val shearFit = withinWindow(params.number("shear_rpm"), 7700.0, 5600.0)
    val hardness = params.number("water_hardness_ppm") / 420
    val wetting = 0.48 * lowTension + 0.33 * doseFit + 0.12 * oilFit + 0.10 * shearFit - 0.10 * hardness
    return doubleArrayOf(
        112 - 86 * wetting,
        0.62 + 1.73 * wetting + 0.23 * oilFit,
        69 + 11 * doseFit + 12 * shearFit + 8 * oilFit - 3.0 * hardness,
        ecoIndex(record.ecoScore, record.costCnyPerKg, dose),
    )
}

private val wallChemistry = mapOf(
    "chitosan" to 0.94, "sodium_alginate" to 0.87, "gelatin_gum_arabic" to 0.84,
    "sodium_lignosulfonate" to 0.66, "beeswax_stearic" to 0.49, "zein" to 0.71,
)

private fun simulateCapsules(params: Map<String, Any>, record: Adjuvant): DoubleArray {
    val ratio = params.number("core_wall_ratio")
    val dose = params.number("surfactant_pct")
    val chemistry = wallChemistry.getValue(record.key)
    val surfactant = withinWindow(dose, 0.52, 0.52)
    val wallFit = withinWindow(ratio, 2.3, 1.95)
    val cure = withinWindow(params.number("crosslink_temp_c"), 38.0, 23.0)
    val mixing = withinWindow(params.number("stir_speed_rpm"), 1190.0, 950.0)
    val performance = 0.35 * chemistry + 0.23 * surfactant + 0.23 * wallFit + 0.12 * cure + 0.07 * mixing
    return doubleArrayOf(
        114 - 73 * performance,
        55 + 42 * performance,
        45 + 48 * performance + 4 * cure,
        ecoIndex(record.ecoScore, record.costCnyPerKg, 2.5 / ratio) + 0.68 * dose,
    )
}

private fun simulateBotanical(params: Map<String, Any>, record: Adjuvant): DoubleArray {
    val dose = params.number("adjuvant_pct")
    val cosolvent = params.number("cosolvent_pct")
    val tension = (44 - record.surfaceTensionMnM) / 21
    val doseFit = withinWindow(dose, maxOf(0.35, record.recommendedDosagePct), 0.68)
    val solvent = withinWindow(cosolvent, 6.8, 6.7)
    val temperature = withinWindow(params.number("homogenize_temp_c"), 37.0, 23.0)
    val ph = withinWindow(params.number("ph_value"), 6.1, 1.65)
    val wetting = 0.43 * tension + 0.30 * doseFit + 0.12 * solvent + 0.08 * temperature + 0.10 * ph
    return doubleArrayOf(
        110 - 84 * wetting,
        0.53 + 1.79 * wetting + 0.23 * solvent,
        66 + 10 * doseFit + 9 * solvent + 7 * temperature + 7 * ph,
        ecoIndex(record.ecoScore, record.costCnyPerKg, dose) + 0.065 * cosolvent,
    )
}

private fun Map<String, Any>.number(name: String): Double = (getValue(name) as Number).toDouble()

fun loadBuiltinDataset(caseKey: String): FormulationDataset {
    val case = caseMetadata(caseKey)
    val draws = when (caseKey) {
        WHEAT -> wheatDesignDraws
        APPLE -> appleDesignDraws
        else -> botanicalDesignDraws
    }
    val category = case.featureSpecs.filterIsInstance<FeatureSpec.Categorical>().single()
    val continuous = case.featureSpecs.filterIsInstance<FeatureSpec.Continuous>()
    val entrySize = 1 + (continuous.size - 1) + case.allObjectives.size
    val rows = List(case.nRuns) { runIndex ->
        val start = runIndex * entrySize
        val designIndex = draws[start]
        val key = category.choices[designIndex / case.runsPerCategory]
        val params = buildMap<String, Any> {
            put(category.name, key)
            var lhsCoordinateIndex = start + 1
            for (spec in continuous) {
                val value = when (spec.name) {
                    "adjuvant_pct", "surfactant_pct" -> {
                        val repetition = designIndex % case.runsPerCategory
                        val fraction = 0.12 + repetition * ((0.91 - 0.12) / (case.runsPerCategory - 1))
                        roundTo(spec.low + fraction * (spec.high - spec.low), 1000.0)
                    }
                    else -> draws[lhsCoordinateIndex++] / 1000.0
                }
                put(spec.name, value)
            }
        }
        val record = ADJUVANT_DB.getValue(key)
        val responses = when (caseKey) {
            WHEAT -> simulateWheat(params, record)
            APPLE -> simulateCapsules(params, record)
            else -> simulateBotanical(params, record)
        }
        val noiseStart = start + entrySize - responses.size
        val objectives = case.allObjectives.mapIndexed { index, name ->
            name to roundTo(responses[index] + draws[noiseStart + index] / 100000000.0, 10000.0)
        }.toMap()
        FormulationSample(runIndex.toLong() + 1, params, objectives, "内置演示数据")
    }
    return FormulationDataset(case, rows)
}

private val csvNumber = Regex("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?")

private fun finiteNumber(value: Any?, label: String): Double {
    val number = when (value) {
        is Number -> value.toDouble()
        is String -> value.trim().takeIf(csvNumber::matches)?.toDoubleOrNull()
        else -> null
    }
    require(number != null && number.isFinite()) { "${label}必须为有限数值。" }
    return number
}

internal fun validateRange(value: Double, name: String, label: String) {
    require(value.isFinite()) { "${label}必须为有限数值。" }
    when {
        name == CONTACT_ANGLE -> require(value > 0 && value < 180) { "接触角必须大于 0° 且小于 180°。" }
        name == "ph_value" -> require(value in 0.0..14.0) { "${label}必须在 0 至 14 之间。" }
        name.endsWith("_pct") -> require(value in 0.0..100.0) { "${label}必须在 0 至 100 之间。" }
        else -> require(value >= 0) { "${label}必须为非负数。" }
    }
}

private fun canonicalCategory(value: Any?): String {
    require(value is String && value.isNotBlank()) { "助剂或壁材分类值须为非空文本。" }
    return getAdjuvant(value)?.key ?: value.trim()
}

private fun median(values: List<Double>): Double {
    val sorted = values.sorted()
    val center = sorted.size / 2
    return if (sorted.size % 2 == 0) (sorted[center - 1] + sorted[center]) / 2 else sorted[center]
}

private fun estimatedEco(case: FormulationCase, params: Map<String, Any>): Double {
    val record = getAdjuvant(params.getValue(case.categoricalCol) as String)
    val eco: Double
    val cost: Double
    if (record == null) {
        val choices = caseMetadata(case.key).featureSpecs.filterIsInstance<FeatureSpec.Categorical>().single().choices
        val reference = choices.map { ADJUVANT_DB.getValue(it) }
        eco = median(reference.map { it.ecoScore })
        cost = median(reference.map { it.costCnyPerKg })
    } else {
        eco = record.ecoScore
        cost = record.costCnyPerKg
    }
    return if (case.key == APPLE) {
        val ratio = params.number("core_wall_ratio")
        require(ratio > 0.0) { "估算生态成本时芯壁质量比必须大于 0。" }
        ecoIndex(eco, cost, 2.5 / ratio) + 0.68 * params.number("surfactant_pct")
    } else {
        val cosolvent = (params["cosolvent_pct"] as? Number)?.toDouble() ?: 0.0
        ecoIndex(eco, cost, params.number("adjuvant_pct")) + 0.065 * cosolvent
    }
}

internal fun normalizeSampleParams(case: FormulationCase, params: Map<String, Any>): Map<String, Any> {
    val missing = (case.featureCols - params.keys).sorted()
    require(missing.isEmpty()) { "回写样本缺失配方参数：${missing.joinToString()}" }
    return case.featureSpecs.associate { spec ->
        val label = case.fieldLabels.getValue(spec.name)
        val value = when (spec) {
            is FeatureSpec.Categorical -> canonicalCategory(params[spec.name]).also {
                require(it in spec.choices) { "${label}不在当前案例的可用分类中：$it" }
            }
            is FeatureSpec.Continuous -> finiteNumber(params[spec.name], label).also {
                require(it in spec.low..spec.high) { "${label}超出当前配方设计范围。" }
                validateRange(it, spec.name, label)
            }
        }
        spec.name to value
    }
}

fun appendMeasuredSample(
    dataset: FormulationDataset,
    params: Map<String, Any>,
    measuredAngleDeg: Double,
    retentionOrStability: Double? = null,
    ecoCostIndex: Double? = null,
): FormulationDataset {
    val case = dataset.case
    validateRange(measuredAngleDeg, CONTACT_ANGLE, "实测接触角")
    val normalizedParams = normalizeSampleParams(case, params)
    val primary = case.primaryRetentionCol
    val capsule = primary == "encapsulation_eff_pct"
    val intrinsic = Math.toRadians(if (capsule) 35.0 else 28.0)
    val fraction = ((1 + cos(Math.toRadians(measuredAngleDeg))) / (1 + cos(intrinsic))).coerceIn(0.0, 1.0)
    val secondary = if (capsule) "rainfastness_pct" else "emulsion_stability_pct"
    val estimates = mutableListOf(case.fieldLabels.getValue(secondary))
    val primaryValue = retentionOrStability ?: run {
        estimates.add(case.fieldLabels.getValue(primary))
        if (capsule) 57 + 40 * fraction else 0.42 + 2.12 * fraction
    }
    val ecoValue = ecoCostIndex ?: run {
        estimates.add(FIELD_LABELS.getValue(ECO_COST))
        estimatedEco(case, normalizedParams)
    }
    validateRange(primaryValue, primary, case.fieldLabels.getValue(primary))
    validateRange(ecoValue, ECO_COST, FIELD_LABELS.getValue(ECO_COST))
    val id = (dataset.rows.maxOfOrNull { it.runId } ?: 0L) + 1
    require(id in 1 until MAX_EXACT_RUN_ID) { "试验编号超出支持范围。" }
    val row = FormulationSample(
        id,
        normalizedParams,
        mapOf(
            CONTACT_ANGLE to measuredAngleDeg,
            primary to primaryValue,
            secondary to if (capsule) 48 + 47 * fraction else 70 + 27 * fraction,
            ECO_COST to ecoValue,
        ),
        "Tab 1 实测接触角。" + estimates.joinToString("、") + "为估算值。",
    )
    return dataset.copy(rows = dataset.rows + row)
}

private fun looksLikeSpreadsheetFormula(value: String): Boolean {
    val normalized = Normalizer.normalize(value, Normalizer.Form.NFKC)
    val first = normalized.trimStart { it.isWhitespace() || it == '\uFEFF' }.firstOrNull()
    return normalized.firstOrNull() in listOf('\t', '\r', '\n') || first in listOf('=', '+', '-', '@')
}

/** Encodes a CSV cell, adding a spreadsheet text marker to formula-like strings. */
internal fun safeCsvCell(value: Any?): String {
    val cell = value?.toString().orEmpty()
    val guarded = if (value is CharSequence && looksLikeSpreadsheetFormula(cell.dropWhile { it == '\'' })) {
        "'$cell"
    } else cell
    return if (guarded.any { it == ',' || it == '"' || it == '\r' || it == '\n' }) {
        "\"${guarded.replace("\"", "\"\"")}\""
    } else guarded
}

private fun csvTextValue(value: String): String =
    if (value.startsWith("'") && looksLikeSpreadsheetFormula(value.dropWhile { it == '\'' })) value.drop(1) else value

private fun readCsvRows(csvText: String): List<List<String>> {
    val text = csvText.removePrefix("\uFEFF")
    require(text.isNotBlank()) { "导入文件为空。" }
    val rows = mutableListOf<List<String>>()
    var row = mutableListOf<String>()
    val field = StringBuilder()
    var inQuotes = false
    var closedQuotes = false
    var offset = 0

    fun endField() {
        row.add(field.toString())
        field.clear()
        closedQuotes = false
    }

    fun endRow() {
        endField()
        if (row.any { it.isNotBlank() }) rows.add(row)
        row = mutableListOf()
    }

    while (offset < text.length) {
        val character = text[offset++]
        if (inQuotes) {
            if (character != '"') {
                field.append(character)
            } else if (offset < text.length && text[offset] == '"') {
                field.append(character)
                offset++
            } else {
                inQuotes = false
                closedQuotes = true
            }
            continue
        }
        when (character) {
            ',' -> endField()
            '\r', '\n' -> {
                if (character == '\r' && offset < text.length && text[offset] == '\n') offset++
                endRow()
            }
            '"' -> {
                require(field.isEmpty() && !closedQuotes) { "CSV 引号位置不正确。" }
                inQuotes = true
            }
            else -> {
                require(!closedQuotes) { "CSV 引号结束后必须是分隔符或换行。" }
                field.append(character)
            }
        }
    }
    require(!inQuotes) { "CSV 引号未闭合。" }
    if (row.isNotEmpty() || field.isNotEmpty() || closedQuotes) endRow()
    return rows
}

private val columnIndex = buildMap {
    for ((name, label) in FIELD_LABELS) {
        put(token(name), name)
        put(token(label), name)
    }
}

private fun identifyCase(columns: List<String>): String {
    val available = columns.toSet()
    val matches = BUILTIN_CASES.values.filter { available.containsAll(it.featureCols) }
    require(matches.size == 1) { "无法从表头唯一识别案例，请指定案例并核对配方特征列。" }
    return matches.single().key
}

fun parseDatasetCsv(csvText: String, expectedCaseKey: String? = null): FormulationDataset {
    val grid = readCsvRows(csvText)
    require(grid.size >= 2) { "实验数据表为空，请填写表头与至少一条试验记录。" }
    val header = grid.first()
    require(header.none { it.isBlank() }) { "实验数据表含空白列名。" }
    val columns = header.map { columnIndex[token(it)] ?: it.trim() }
    require(columns.map(::token).toSet().size == columns.size) { "实验数据表包含重复列。" }
    val case = caseMetadata(expectedCaseKey ?: identifyCase(columns))
    val missing = (case.featureCols + case.allObjectives) - columns.toSet()
    require(missing.isEmpty()) { "实验数据缺失必填列：${missing.joinToString()}" }

    val positions = columns.withIndex().associate { (index, name) -> name to index }
    val ids = mutableSetOf<Long>()
    val rows = grid.drop(1).mapIndexed { index, cells ->
        require(cells.size == columns.size) { "实验数据行的字段数与表头不一致。" }
        fun cell(name: String) = cells[positions.getValue(name)]
        fun number(name: String): Double {
            val label = case.fieldLabels.getValue(name)
            val result = finiteNumber(cell(name), label)
            validateRange(result, name, label)
            return result
        }

        val runId = if (RUN_ID in positions) {
            val value = number(RUN_ID)
            require(value >= 1 && value < MAX_EXACT_RUN_ID && round(value) == value) { "试验编号须为不重复的正整数。" }
            value.toLong()
        } else index.toLong() + 1
        require(ids.add(runId)) { "试验编号须为不重复的正整数。" }

        val params = case.featureSpecs.associate { spec ->
            spec.name to when (spec) {
                is FeatureSpec.Categorical -> canonicalCategory(csvTextValue(cell(spec.name)))
                is FeatureSpec.Continuous -> number(spec.name)
            }
        }
        val objectives = case.allObjectives.associateWith(::number)
        val source = positions[MEASUREMENT_SOURCE]?.let { csvTextValue(cells[it]).ifBlank { IMPORTED_SOURCE } } ?: IMPORTED_SOURCE
        FormulationSample(runId, params, objectives, source)
    }

    val specs = case.featureSpecs.map { spec ->
        when (spec) {
            is FeatureSpec.Categorical -> spec.copy(choices = (spec.choices + rows.map { it.params.getValue(spec.name) as String }).distinct())
            is FeatureSpec.Continuous -> spec.copy(
                low = minOf(spec.low, rows.minOf { it.params.number(spec.name) }),
                high = maxOf(spec.high, rows.maxOf { it.params.number(spec.name) }),
            )
        }
    }
    return FormulationDataset(
        case.copy(dataDisclaimer = "数据来自本次导入的实验表。", featureSpecs = specs, nRuns = rows.size),
        rows,
    )
}

fun generateCsvTemplate(caseKey: String = WHEAT): String {
    val dataset = loadBuiltinDataset(caseKey)
    return writeDatasetCsv(dataset.case.featureCols + dataset.case.allObjectives, dataset.rows.take(3))
}

fun exportDatasetCsv(dataset: FormulationDataset): String {
    val columns = listOf(RUN_ID) + dataset.case.featureCols + dataset.case.allObjectives + MEASUREMENT_SOURCE
    return writeDatasetCsv(columns, dataset.rows)
}

private fun writeDatasetCsv(columns: List<String>, rows: List<FormulationSample>): String = buildString {
    append(columns.joinToString(",") { safeCsvCell(it) })
    append("\r\n")
    for (row in rows) {
        append(columns.joinToString(",") { column ->
            val value = when (column) {
                RUN_ID -> row.runId
                MEASUREMENT_SOURCE -> row.measurementSource
                else -> row.params[column] ?: row.objectives.getValue(column)
            }
            safeCsvCell(value)
        })
        append("\r\n")
    }
}
// Fixed-point traces from the desktop NumPy seeds preserve the exact demonstration data.
// Each row contains its stratified sample index, three rounded LHS coordinates (×1000),
// and the four scaled response perturbations (×100000000), in final shuffled order.
private val wheatDesignDraws = intArrayOf(
    11, 3209, 3873000, 241000, -82172405, -4176002, -67628463, 571840,
    20, 4794, 5623000, 30000, -64239854, -2687187, 43267090, -452399,
    28, 10081, 9250000, 78000, 8832873, -1975642, 26166394, 3945164,
    7, 11182, 5222000, 344000, 45276897, 130632, 57654284, 628771,
    3, 3402, 6508000, 52000, -74541620, -3197695, -21960433, 2874731,
    16, 5097, 4794000, 193000, 115869396, -1678485, 63519337, -761884,
    22, 11628, 9060000, 165000, 57199894, -777320, 53354753, -591227,
    24, 5563, 8120000, 67000, -10504143, -2155372, -45853020, 1150507,
    9, 4211, 8744000, 325000, 80589428, 103483, 15103640, -1230760,
    10, 7752, 7493000, 104000, -59148986, 1037190, 72643268, -574155,
    6, 9602, 4244000, 301000, -321224, 3215785, -70992401, -3915768,
    26, 4389, 7005000, 90000, 47677597, -1796745, 829910, -7327292,
    21, 9295, 7669000, 157000, 78417613, -89822, 1285601, 2627376,
    14, 11901, 9565000, 315000, -43420644, 1158633, 90650580, 1865462,
    5, 12222, 4615000, 412000, -2179871, 3744101, 42969070, 5281190,
    1, 5328, 3953000, 270000, -87786019, -795903, 54275907, 75555,
    13, 10874, 7264000, 403000, 130760191, 1644753, 61075667, 2653724,
    0, 7300, 5082000, 286000, 42967217, 1779770, 43507356, -149403,
    19, 12726, 8413000, 232000, 123701920, 583852, 68041030, -978064,
    17, 7020, 5445000, 145000, 55566883, -162831, 79858072, -3442695,
    23, 5946, 9843000, 207000, 3867869, 6362198, 96313990, 1090848,
    18, 8668, 6600000, 365000, 19864873, 1219619, -21827150, 365958,
    8, 8539, 8826000, 121000, 56433238, -2299496, 47402034, 2603822,
    30, 7494, 8345000, 253000, 125933464, -395031, 24820233, -1701396,
    12, 8120, 5900000, 216000, 62573199, 1746895, -23590527, 1598829,
    4, 10291, 3570000, 393000, -88758271, -296301, -23920679, 3774714,
    27, 9067, 9728000, 352000, -10406619, 53345, -75452303, -2876357,
    31, 10609, 6310000, 134000, -67787848, -3589210, -37110870, 6778686,
    25, 6595, 6873000, 372000, -3514479, -1010228, 5990600, -762034,
    29, 3770, 7886000, 281000, -121207353, 1866726, 9795635, -3011513,
    15, 12418, 5993000, 44000, -105072301, -1429964, 38592738, 4600148,
    2, 6195, 4419000, 176000, 86727756, 602470, 38208938, -5088147,
)

private val appleDesignDraws = intArrayOf(
    27, 2717, 47047, 1434000, -35755391, -14069139, -45480147, -680129,
    24, 2068, 43419, 1678000, 24932055, 44254024, -13485176, -716504,
    13, 1241, 37798, 1220000, 179509710, 78397675, -38809604, -2078280,
    6, 3947, 55849, 1127000, 65936974, 52119467, 51983381, -2864259,
    21, 2025, 24917, 1161000, -154521149, 5799501, 73741480, -4116817,
    5, 3579, 34199, 908000, -40287473, -5843834, 8497518, -4632440,
    15, 3756, 27020, 1633000, -29961645, -5878760, 26218965, -3682499,
    22, 2169, 27676, 789000, 201735824, -34809460, -56097631, -6068575,
    17, 3521, 26154, 737000, 63520507, -34914547, 90035136, -693415,
    28, 3281, 55040, 869000, 19627531, 20832187, 8204622, 1004506,
    26, 2614, 49861, 1748000, -124025431, -11841988, 26031814, -3569859,
    12, 1513, 30306, 1376000, -133178562, -50084525, -2673271, 508096,
    11, 2367, 49005, 656000, -101976562, -94033216, 32213902, 4127450,
    9, 3861, 36638, 1524000, 44570656, -45378059, -37392692, 3831891,
    2, 1774, 48166, 550000, 87843066, 20997775, 12429061, -2647524,
    25, 2861, 57140, 1099000, 1783051, -87678266, -42401531, -4975284,
    4, 1343, 45920, 1052000, 54781960, -53781602, -50895119, -3729093,
    0, 3644, 53329, 1474000, -30343150, -19961085, 12520600, -5663446,
    1, 2996, 42420, 709000, 77964550, -2156513, -9658597, -5618494,
    7, 1911, 31479, 612000, -108456499, 51180422, 4987620, -3805124,
    8, 3087, 41316, 1769000, -38547081, -18178061, 23085084, -1416463,
    10, 2441, 34950, 961000, 76334320, 164272031, 63130431, -1083036,
    14, 1685, 53003, 838000, 64917494, 33887293, 54818281, 2871108,
    29, 3358, 38960, 537000, -73529023, -97967977, -60250433, -3069296,
    16, 3174, 29212, 1006000, 62754323, -1085118, -25154872, 5783872,
    19, 2586, 44699, 1355000, 35142442, 99507163, -9649508, -4815221,
    23, 1619, 58251, 1288000, 145725919, -97978225, 5285617, -2219139,
    3, 1449, 32694, 1617000, -14151243, -48578192, -80109987, -3243783,
    18, 2919, 39719, 1573000, -147980448, 17408115, -135789690, 1175518,
    20, 2289, 51161, 1247000, -74286011, -2508622, -106755410, -3014926,
)

private val botanicalDesignDraws = intArrayOf(
    16, 5404, 30408, 5122, 121589138, 683945, 29345475, -1972209,
    1, 11754, 45107, 5851, 781900, -1268149, -9622874, 4933976,
    19, 7323, 47907, 7046, -25101441, 1399218, -43029795, 455506,
    8, 6441, 44233, 6130, -114366118, -615045, -63256678, 3106268,
    3, 7848, 37663, 5205, 33585544, -1919549, 72026044, -4077564,
    12, 4445, 38327, 6488, 88636581, 1086605, -24354446, -2518438,
    18, 10128, 27401, 5964, -39981115, 384557, 74766729, 831089,
    20, 4689, 32294, 7237, 84515847, 1749757, -91610940, -2428711,
    15, 10764, 23426, 6627, 92516025, -3788446, -11282301, 4913649,
    5, 6809, 53057, 6426, 39351112, 746317, 120039493, 11656274,
    22, 9851, 50684, 6718, 40656744, -1237408, 26688678, -1325475,
    10, 11166, 35414, 6364, 44410378, -369859, 41889027, -2441342,
    26, 3674, 28342, 5578, -86470537, -2208001, 5294764, 1061346,
    21, 8852, 28876, 7190, 20767532, 3178212, 36042591, -5813349,
    23, 5703, 39157, 4873, -81825934, -1275657, 60228360, 13416586,
    14, 7975, 33559, 6970, -25488909, -2331699, 96969008, -4208079,
    17, 6992, 24518, 7365, 11081720, -380536, 78311432, 804339,
    2, 10592, 46629, 6862, 148423246, -160259, 55505006, 1330357,
    6, 3964, 42022, 6058, 39262356, 1535617, -77555470, 1076594,
    13, 2676, 31733, 4920, -46614926, -385952, -10897484, 24578,
    27, 6188, 48650, 5751, -33346289, 732194, 35309427, -3086973,
    4, 8499, 51782, 5488, -112275774, 1500533, -13826646, 2759627,
    25, 3398, 25805, 5030, 16485314, -3030684, 72310577, -1913623,
    11, 9088, 49740, 5423, -157546969, -3282336, 52019605, -3207082,
    24, 4920, 42782, 6820, -33332378, 243282, 32335915, -879389,
    0, 9510, 54595, 6245, -99234295, 549470, 25511716, 3902795,
    7, 11381, 40746, 5280, -40646880, 802608, 26716686, 3014760,
    9, 2985, 36161, 5693, -64267138, 1048271, 27266634, 3544952,
)
