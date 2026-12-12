package com.leafdrop.ai.core

import java.security.MessageDigest
import kotlin.math.cos
import kotlin.math.roundToLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FormulationDbTest {
    @Test
    fun catalogMatchesDesktopAndRecognizesAllFiveHighRiskControls() {
        assertEquals(32, ADJUVANT_DB.size)
        val riskKeys = setOf("np_10", "op_10", "xylene", "dmf", "toluene")
        assertEquals(riskKeys, ADJUVANT_DB.keys.filter(::isHighRiskAdjuvant).toSet())
        assertEquals(27, ADJUVANT_DB.keys.count { !isHighRiskAdjuvant(it) })
        for (name in listOf("ＮＰ－１０", "OP-10", "二甲苯", "二甲基甲酰胺", "甲苯")) {
            assertTrue(name, isHighRiskAdjuvant(name))
        }
        assertFalse(isHighRiskAdjuvant("硅氧烷复配试样"))
        assertEquals("apg_0810", getAdjuvant(" 烷基糖苷 Ｃ８—Ｃ１０ ")?.key)
        assertEquals("tween_80", getAdjuvant("POLYSORBATE 80")?.key)

        val catalog = ADJUVANT_DB.values.joinToString("\n") { row ->
            val names = listOf(row.key, row.nameZh, row.nameEn, row.category, row.ecoToxicityTier, row.biodegradability)
            val values = listOf(row.hlb, row.cmcMgL, row.surfaceTensionMnM, row.ecoScore, row.costCnyPerKg, row.recommendedDosagePct)
            (names + values.map(::scaledNumber) + row.compatibilityNotes + row.aliases).joinToString("|")
        }
        assertEquals("3f4170150dda82e605957f6aa002fd5a04411986eed4f8b9d2f286d97c27dce1", sha256(catalog))
    }

    @Test
    fun cropRankingsAndReplacementDifferencesMatchDesktop() {
        val rankings = mapOf(
            "wheat_wax" to listOf("apg_1214", "rhamnolipid", "apg_0810", "alkyl_polyglucoside_amide", "trisiloxane_silwet", "sophorolipid"),
            "apple_cab_hydrophobic" to listOf("sophorolipid", "apg_1214", "rhamnolipid", "apg_0810", "alkyl_polyglucoside_amide", "ethyl_lactate"),
            "rice_leaf_microstructure" to listOf("apg_1214", "rhamnolipid", "trisiloxane_silwet", "apg_0810", "alkyl_polyglucoside_amide", "sophorolipid"),
            "general_foliar" to listOf("apg_1214", "tea_saponin", "rhamnolipid", "sucrose_ester", "sophorolipid", "apg_0810"),
        )
        assertEquals(rankings.keys, CROP_WETTABILITY_PROFILES.keys)
        for ((crop, ranking) in rankings) {
            assertEquals(crop, ranking, recommendGreenAdjuvants(crop).map { it.adjuvant.key })
        }
        val replacement = recommendGreenAdjuvants(replaceKey = "ＮＰ－１０").first()
        assertEquals("apg_1214", replacement.adjuvant.key)
        assertEquals(82.725, replacement.suitabilityScore, 1e-12)
        assertEquals(6.9, requireNotNull(replacement.ecoScoreReduction), 1e-12)
        assertEquals(-4.1, requireNotNull(replacement.tensionDiffMnM), 1e-12)
        assertTrue(replacement.reason.contains("生态分变化 -6.9"))
        assertTrue(recommendGreenAdjuvants(allowSilicone = false, topK = 32).none { it.adjuvant.key == "trisiloxane_silwet" })
        assertTrue(recommendGreenAdjuvants(topK = 0).isEmpty())
        assertThrows(IllegalArgumentException::class.java) { recommendGreenAdjuvants(maxEcoScore = Double.NaN) }
    }

    @Test
    fun builtInDesignsAreReproducibleAndMatchAllDesktopRows() {
        val expected = mapOf(
            "wheat_wax_nanoemulsion" to (32 to "123df79780789e04c678316dd33333917b0a3fe8c8236aaf05469064194e44e3"),
            "apple_leaf_microcapsule" to (30 to "c22051c4a5d283f5505a17b65dbe98b325de9a28ef1508aa62bfd8cfead292bf"),
            "botanical_ew_formulation" to (28 to "c295af0658fc59e9b6520ff8df480627aed01f6d0b5d34632488628411c9f336"),
        )
        assertEquals(expected.keys, BUILTIN_CASES.keys)
        for ((key, expectation) in expected) {
            val (size, digest) = expectation
            val dataset = loadBuiltinDataset(key)
            assertEquals(dataset, loadBuiltinDataset(key))
            assertEquals(size, dataset.rows.size)
            val case = dataset.case
            val projection = dataset.rows.joinToString("\n") { row ->
                assertEquals("内置演示数据", row.measurementSource)
                for (spec in case.featureSpecs) {
                    val value = row.params.getValue(spec.name)
                    when (spec) {
                        is FeatureSpec.Categorical -> assertTrue(value in spec.choices)
                        is FeatureSpec.Continuous -> assertTrue((value as Number).toDouble() in spec.low..spec.high)
                    }
                }
                val features = case.featureCols.drop(1).map { (row.params.getValue(it) as Number).toDouble() }
                val objectives = case.allObjectives.map { row.objectives.getValue(it) }
                (listOf(row.runId.toString(), row.params.getValue(case.categoricalCol) as String) +
                    (features + objectives).map(::scaledNumber)).joinToString(",")
            }
            assertEquals(key, digest, sha256(projection))
        }
    }

    @Test
    fun appendsMeasuredAnglesWithCassieBaxterAndExplicitDataSources() {
        val dataset = loadBuiltinDataset("wheat_wax_nanoemulsion")
        val params = dataset.rows.first().params + ("adjuvant_type" to "烷基糖苷0810")
        val appended = appendMeasuredSample(dataset, params, 60.0)
        val new = appended.rows.last()
        val fraction = 1.5 / (1 + cos(Math.toRadians(28.0)))
        assertEquals(32, dataset.rows.size)
        assertEquals(33L, new.runId)
        assertEquals("apg_0810", new.params.getValue("adjuvant_type"))
        assertEquals(60.0, new.objectives.getValue("contact_angle_deg"), 0.0)
        assertEquals(0.42 + 2.12 * fraction, new.objectives.getValue("retention_mg_cm2"), 1e-12)
        assertEquals(70 + 27 * fraction, new.objectives.getValue("emulsion_stability_pct"), 1e-12)
        val dose = params.getValue("adjuvant_pct") as Double
        assertEquals(1.1 + 0.53 * 1.8 + dose * (0.015 * 17 + 0.07 * 1.8), new.objectives.getValue("eco_cost_index"), 1e-12)
        assertEquals(
            "Tab 1 实测接触角。乳液稳定性 (%)、叶面滞留量 (mg/cm²)、生态成本指数为估算值。",
            new.measurementSource,
        )

        val apple = loadBuiltinDataset("apple_leaf_microcapsule")
        val measured = appendMeasuredSample(apple, apple.rows.first().params, 90.0, 91.2, 3.5).rows.last()
        assertEquals(91.2, measured.objectives.getValue("encapsulation_eff_pct"), 0.0)
        assertEquals(3.5, measured.objectives.getValue("eco_cost_index"), 0.0)
        assertEquals(48 + 47 / (1 + cos(Math.toRadians(35.0))), measured.objectives.getValue("rainfastness_pct"), 1e-12)
        assertEquals("Tab 1 实测接触角。耐雨水冲刷率 (%)为估算值。", measured.measurementSource)
        assertThrows(IllegalArgumentException::class.java) { appendMeasuredSample(apple, emptyMap(), 90.0) }
        assertThrows(IllegalArgumentException::class.java) { appendMeasuredSample(apple, apple.rows.first().params, 180.0) }
    }

    @Test
    fun csvTemplatesAndExportsRoundTripWithUnicodeHeadersAndAliases() {
        for (key in BUILTIN_CASES.keys) {
            val builtIn = loadBuiltinDataset(key)
            val sample = parseDatasetCsv(generateCsvTemplate(key))
            assertEquals(key, sample.caseKey)
            assertEquals(builtIn.rows.take(3).map { it.objectives }, sample.rows.map { it.objectives })
            assertEquals(builtIn.rows, parseDatasetCsv(exportDatasetCsv(builtIn), key).rows)
        }
        val csv = "\uFEFF" + generateCsvTemplate()
            .replaceFirst("tween_80", "聚山梨酯８０")
            .replaceFirst("adjuvant_type", "助剂类型")
            .replaceFirst("contact_angle_deg", "接触角 (°)")
            .replaceFirst("3873.0", "12000")
        val result = parseDatasetCsv(csv)
        assertEquals("tween_80", result.rows.first().params.getValue("adjuvant_type"))
        val shear = result.case.featureSpecs.filterIsInstance<FeatureSpec.Continuous>().single { it.name == "shear_rpm" }
        assertEquals(12000.0, shear.high, 0.0)
        assertEquals("用户导入实验数据", result.rows.first().measurementSource)
        assertEquals(result.rows, parseDatasetCsv(exportDatasetCsv(result)).rows)
    }

    @Test
    fun csvEscapesFormulasAndPreservesMultilineQuotedText() {
        val dataset = loadBuiltinDataset("wheat_wax_nanoemulsion")
        val text = "  =SUM(1,2)\r\n\"备注\""
        val changed = dataset.copy(rows = listOf(dataset.rows.first().copy(measurementSource = text)))
        val csv = exportDatasetCsv(changed)
        assertTrue(csv.contains("\"'  =SUM(1,2)\r\n\"\"备注\"\"\""))
        assertEquals(changed.rows, parseDatasetCsv(csv).rows)
        for (prefix in listOf("=", "+", "-", "@", "＝", "\t")) {
            assertTrue(safeCsvCell(prefix + "TEXT").startsWith("'"))
        }
        assertEquals("-1.5", safeCsvCell(-1.5))
        val quotedLiteral = changed.rows.first().copy(measurementSource = "'@研究样本")
        val literalCsv = exportDatasetCsv(changed.copy(rows = listOf(quotedLiteral)))
        assertEquals(quotedLiteral, parseDatasetCsv(literalCsv).rows.single())
    }

    @Test
    fun csvRejectsMissingDuplicateOrMalformedColumnsAndInvalidNumericRanges() {
        val wheat = generateCsvTemplate()
        for (invalid in listOf(
            wheat.replaceFirst("contact_angle_deg", "retention_mg_cm2"),
            wheat.replaceFirst("contact_angle_deg", "angle"),
            wheat.replaceFirst("79.5888", "180"),
            wheat.replaceFirst("79.5888", "0"),
            wheat.replaceFirst("79.5888", "NaN"),
            wheat.replaceFirst("0.874", "100.001"),
            wheat.replaceFirst("3873.0", "-1"),
            wheat.replaceFirst("79.5888", "\"79.5888"),
            wheat.replaceFirst("79.5888", "79.5888,3"),
        )) {
            assertThrows(IllegalArgumentException::class.java) { parseDatasetCsv(invalid) }
        }
        assertThrows(IllegalArgumentException::class.java) { parseDatasetCsv(wheat, "apple_leaf_microcapsule") }
    }

    private fun scaledNumber(number: Double): String = (number * 10000).roundToLong().toString()

    private fun sha256(input: String): String = MessageDigest.getInstance("SHA-256")
        .digest(input.toByteArray(Charsets.UTF_8))
        .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
}
