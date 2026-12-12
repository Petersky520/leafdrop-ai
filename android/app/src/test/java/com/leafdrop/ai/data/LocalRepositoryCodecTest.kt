package com.leafdrop.ai.data

import com.leafdrop.ai.core.ContactAngleEngine
import com.leafdrop.ai.core.FeatureSpec
import com.leafdrop.ai.core.PhysicalPair
import com.leafdrop.ai.core.exportDatasetCsv
import com.leafdrop.ai.core.loadBuiltinDataset
import java.nio.charset.Charset
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LocalRepositoryCodecTest {
    @Test
    fun datasetRoundTripsExtendedDesignAndAllRows() {
        val original = loadBuiltinDataset("wheat_wax_nanoemulsion")
        val oldRange = original.case.featureSpecs.filterIsInstance<FeatureSpec.Continuous>().first()
        val newRange = oldRange.copy(high = oldRange.high + 0.125)
        val category = "甜菜碱·室内第 3 组"
        val specs = original.case.featureSpecs.map { spec ->
            when {
                spec is FeatureSpec.Categorical -> spec.copy(choices = spec.choices + category)
                spec.name == oldRange.name -> newRange
                else -> spec
            }
        }
        val row = original.rows.first().copy(
            runId = 2_147_483_650L,
            params = original.rows.first().params + mapOf(original.case.categoricalCol to category, newRange.name to newRange.high),
            objectives = original.rows.first().objectives + ("field_retention_pct" to 71.25),
            measurementSource = "现场实测，样品 \"甲\"\n第 2 次复验",
        )
        val dataset = original.copy(
            case = original.case.copy(featureSpecs = specs, dataDisclaimer = "部分为实测"),
            rows = original.rows + row,
        )

        assertEquals(dataset, decodeDatasetJson(encodeDatasetJson(dataset)))
    }

    @Test
    fun physicalPairsRoundTripIncludingExplicitlyClearedList() {
        val pairs = ContactAngleEngine.EXAMPLE_PHYSICAL_PAIRS + PhysicalPair("稻叶 β", 123.456, 120.375, "备注\n试验 √")

        assertEquals(pairs, decodePhysicalPairsJson(encodePhysicalPairsJson(pairs)))
        assertEquals(emptyList<PhysicalPair>(), decodePhysicalPairsJson(encodePhysicalPairsJson(emptyList())))
    }

    @Test
    fun damagedDatasetIsRejectedWithValidationResults() {
        val builtin = loadBuiltinDataset("wheat_wax_nanoemulsion")
        val encoded = encodeDatasetJson(builtin)
        val root = JSONObject(encoded)
        val first = root.getJSONArray("rows").getJSONObject(0)
        val params = first.getJSONObject("params")
        val feature = builtin.case.featureSpecs.filterIsInstance<FeatureSpec.Continuous>().first()
        params.put(feature.name, feature.high + 1)

        assertThrows(IllegalArgumentException::class.java) { decodeDatasetJson(encoded.dropLast(1)) }
        assertThrows(IllegalArgumentException::class.java) { decodeDatasetJson("$encoded 内容") }
        assertThrows(IllegalArgumentException::class.java) { decodeDatasetJson(root.toString()) }
        assertThrows(IllegalArgumentException::class.java) {
            decodeDatasetJson(JSONObject(encoded).put("version", 999).toString())
        }

        params.put(feature.name, "${feature.low}")
        assertThrows(IllegalArgumentException::class.java) { decodeDatasetJson(root.toString()) }

        params.put(feature.name, feature.low)
        first.getJSONObject("objectives").put("field_retention_pct", 0)
        assertThrows(IllegalArgumentException::class.java) { decodeDatasetJson(root.toString()) }
    }

    @Test
    fun damagedPhysicalPairsAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { decodePhysicalPairsJson("空白文件") }
        val encoded = encodePhysicalPairsJson(listOf(PhysicalPair("甜菜叶", 0.0, 180.0)))
        val root = JSONObject(encoded)
        val pair = root.getJSONArray("pairs").getJSONObject(0)

        pair.put("leafdropAngleDeg", 180.01)
        assertThrows(IllegalArgumentException::class.java) { decodePhysicalPairsJson(root.toString()) }
        pair.put("leafdropAngleDeg", "180.0")
        assertThrows(IllegalArgumentException::class.java) { decodePhysicalPairsJson(root.toString()) }
    }

    @Test
    fun csvImportRecognizesUtf8BomAndGb18030() {
        val dataset = loadBuiltinDataset("wheat_wax_nanoemulsion")
        val expected = dataset.rows.map { it.measurementSource }
        val csv = exportDatasetCsv(dataset)

        assertEquals(expected, decodeDatasetCsv(("\uFEFF$csv").toByteArray()).rows.map { it.measurementSource })
        assertEquals(expected, decodeDatasetCsv(csv.toByteArray(Charset.forName("GB18030"))).rows.map { it.measurementSource })
        assertThrows(IllegalArgumentException::class.java) { decodeDatasetCsv("只有一行".toByteArray()) }
    }

    @Test
    fun optionalFieldRetentionSurvivesCsvExportWithQuotedMultilineCells() {
        val builtin = loadBuiltinDataset("wheat_wax_nanoemulsion")
        val first = builtin.rows.first().copy(
            objectives = builtin.rows.first().objectives + (FIELD_RETENTION_PCT to 72.375),
            measurementSource = "样品 \"甲\", 第一次试验\r\n第二行备注",
        )
        val sample = builtin.copy(rows = listOf(first, builtin.rows[1]))
        val csv = exportDatasetCsvIncludingFieldRetention(sample)

        assertEquals(sample.rows, decodeDatasetCsv(csv.toByteArray()).rows)
        assertThrows(IllegalArgumentException::class.java) { decodeDatasetCsv(csv.replace(",72.375", ",0").toByteArray()) }
        assertThrows(IllegalArgumentException::class.java) { decodeDatasetCsv(csv.replace(",72.375", ",100.1").toByteArray()) }
    }
}
