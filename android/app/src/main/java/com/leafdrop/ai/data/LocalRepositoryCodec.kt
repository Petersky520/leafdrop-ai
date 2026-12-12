package com.leafdrop.ai.data

import com.leafdrop.ai.core.FeatureSpec
import com.leafdrop.ai.core.FormulationCase
import com.leafdrop.ai.core.FormulationDataset
import com.leafdrop.ai.core.FormulationSample
import com.leafdrop.ai.core.PhysicalPair
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

private const val VERSION = 1

fun encodeDatasetJson(dataset: FormulationDataset): String = JSONObject().apply {
    put("version", VERSION)
    put("case", encodeCase(dataset.case))
    put("rows", JSONArray().apply {
        for (row in dataset.rows) {
            validateSample(dataset.case, row)
            put(JSONObject().apply {
                put("runId", row.runId)
                put("params", JSONObject(row.params))
                put("objectives", JSONObject(row.objectives))
                put("measurementSource", row.measurementSource)
            })
        }
    })
}.toString()

fun decodeDatasetJson(json: String): FormulationDataset = decodeState(json, "配方数据") { root ->
    val case = decodeCase(root.getJSONObject("case"))
    val records = root.getJSONArray("rows")
    val rows = List(records.length()) { index ->
        val record = records.getJSONObject(index)
        val params = record.getJSONObject("params")
        val objectives = record.getJSONObject("objectives")
        require(params.keys().asSequence().toSet() == case.featureCols.toSet()) { "配方因子列不完整或重复。" }
        FormulationSample(
            runId = record.wholeNumber("runId"),
            params = case.featureSpecs.associate { spec ->
                spec.name to when (spec) {
                    is FeatureSpec.Categorical -> params.text(spec.name)
                    is FeatureSpec.Continuous -> params.number(spec.name)
                }
            },
            objectives = objectives.keys().asSequence().associateWith(objectives::number),
            measurementSource = record.text("measurementSource"),
        ).also { validateSample(case, it) }
    }
    FormulationDataset(case, rows)
}

fun encodePhysicalPairsJson(pairs: List<PhysicalPair>): String = JSONObject().apply {
    put("version", VERSION)
    put("pairs", JSONArray().apply {
        for (pair in pairs) {
            put(JSONObject().apply {
                put("surface", pair.surface)
                put("referenceAngleDeg", pair.referenceAngleDeg)
                put("leafdropAngleDeg", pair.leafdropAngleDeg)
                put("notes", pair.notes)
            })
        }
    })
}.toString()

fun decodePhysicalPairsJson(json: String): List<PhysicalPair> = decodeState(json, "实体对照") { root ->
    val pairs = root.getJSONArray("pairs")
    List(pairs.length()) { index ->
        val pair = pairs.getJSONObject(index)
        PhysicalPair(
            surface = pair.text("surface"),
            referenceAngleDeg = pair.number("referenceAngleDeg"),
            leafdropAngleDeg = pair.number("leafdropAngleDeg"),
            notes = pair.text("notes"),
        )
    }
}

private fun encodeCase(case: FormulationCase): JSONObject = JSONObject().apply {
    put("key", case.key)
    put("title", case.title)
    put("dataDisclaimer", case.dataDisclaimer)
    put("categoricalCol", case.categoricalCol)
    put("primaryRetentionCol", case.primaryRetentionCol)
    put("objectiveCols", JSONArray(case.objectiveCols))
    put("allObjectives", JSONArray(case.allObjectives))
    put("maximize", JSONArray(case.maximize))
    put("objectiveDirections", JSONObject(case.objectiveDirections))
    put("fieldLabels", JSONObject(case.fieldLabels))
    put("nRuns", case.nRuns)
    put("runsPerCategory", case.runsPerCategory)
    put("seed", case.seed)
    put("featureSpecs", JSONArray().apply {
        for (spec in case.featureSpecs) {
            put(JSONObject().apply {
                put("name", spec.name)
                when (spec) {
                    is FeatureSpec.Categorical -> {
                        put("type", "categorical")
                        put("choices", JSONArray(spec.choices))
                    }
                    is FeatureSpec.Continuous -> {
                        put("type", "continuous")
                        put("low", spec.low)
                        put("high", spec.high)
                    }
                }
            })
        }
    })
}

private fun decodeCase(record: JSONObject): FormulationCase {
    val specs = record.getJSONArray("featureSpecs")
    val directions = record.getJSONObject("objectiveDirections")
    val labels = record.getJSONObject("fieldLabels")
    val maximize = record.getJSONArray("maximize")
    return FormulationCase(
        key = record.text("key"),
        title = record.text("title"),
        dataDisclaimer = record.text("dataDisclaimer"),
        featureSpecs = List(specs.length()) { index ->
            val spec = specs.getJSONObject(index)
            val name = spec.text("name")
            when (spec.text("type")) {
                "categorical" -> FeatureSpec.Categorical(name, spec.getJSONArray("choices").texts())
                "continuous" -> FeatureSpec.Continuous(name, spec.number("low"), spec.number("high"))
                else -> throw IllegalArgumentException("未知配方因子类型。")
            }
        },
        categoricalCol = record.text("categoricalCol"),
        primaryRetentionCol = record.text("primaryRetentionCol"),
        objectiveCols = record.getJSONArray("objectiveCols").texts(),
        allObjectives = record.getJSONArray("allObjectives").texts(),
        maximize = List(maximize.length()) { index -> requireBoolean(maximize.get(index)) },
        objectiveDirections = directions.keys().asSequence().associateWith { requireBoolean(directions.get(it)) },
        fieldLabels = labels.keys().asSequence().associateWith(labels::text),
        nRuns = record.int("nRuns"),
        runsPerCategory = record.int("runsPerCategory"),
        seed = record.int("seed"),
    )
}

private fun validateSample(case: FormulationCase, sample: FormulationSample) {
    for (spec in case.featureSpecs) {
        val param = sample.params[spec.name]
        val valid = when (spec) {
            is FeatureSpec.Categorical -> param is String && param in spec.choices
            is FeatureSpec.Continuous -> param is Number && param.toDouble() in spec.low..spec.high
        }
        require(valid) { "试验 ${sample.runId} 的 ${case.fieldLabels[spec.name] ?: spec.name} 超出设计范围。" }
    }
    sample.objectives[FIELD_RETENTION_PCT]?.let {
        require(it > 0.0 && it <= 100.0) { "田间实测滞留率须大于 0 且不超过 100%。" }
    }
}

private inline fun <T> decodeState(json: String, label: String, decode: (JSONObject) -> T): T {
    try {
        val tokener = JSONTokener(json)
        val root = tokener.nextValue() as? JSONObject ?: throw IllegalArgumentException("应为 JSON 对象。")
        require(tokener.nextClean() == '\u0000') { "JSON 对象后有多余内容。" }
        require(root.int("version") == VERSION) { "存储版本不受支持。" }
        return decode(root)
    } catch (error: JSONException) {
        throw IllegalArgumentException("${label}的 JSON 结构或字段已损坏。", error)
    } catch (error: IllegalArgumentException) {
        throw IllegalArgumentException("${label}无法读取。${error.message.orEmpty()}", error)
    }
}

private fun JSONObject.text(key: String): String =
    get(key) as? String ?: throw IllegalArgumentException("字段 $key 须为文本。")

private fun JSONArray.texts(): List<String> = List(length()) { index ->
    get(index) as? String ?: throw IllegalArgumentException("文本列表含非文本值。")
}

private fun JSONObject.number(key: String): Double {
    val value = (get(key) as? Number)?.toDouble()
    require(value != null && value.isFinite()) { "字段 $key 须为有限数值。" }
    return value
}

private fun JSONObject.wholeNumber(key: String): Long {
    val value = number(key)
    require(value >= 0.0 && value < (1L shl 53).toDouble() && value.toLong().toDouble() == value) {
        "字段 $key 须为可精确表示的非负整数。"
    }
    return value.toLong()
}

private fun JSONObject.int(key: String): Int {
    val value = wholeNumber(key)
    require(value <= Int.MAX_VALUE) { "字段 $key 超出整数范围。" }
    return value.toInt()
}

private fun requireBoolean(value: Any): Boolean =
    value as? Boolean ?: throw IllegalArgumentException("目标方向须为布尔值。")
