package com.leafdrop.ai.data

import com.leafdrop.ai.core.FormulationDataset
import com.leafdrop.ai.core.exportDatasetCsv
import com.leafdrop.ai.core.parseDatasetCsv
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

internal const val FIELD_RETENTION_PCT = "field_retention_pct"
private val csvDecimal = Regex("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?")

internal fun decodeDatasetCsv(bytes: ByteArray, expectedCaseKey: String? = null): FormulationDataset {
    val hasUtf8Bom = bytes.size >= 3 && bytes[0] == 0xef.toByte() && bytes[1] == 0xbb.toByte() &&
        bytes[2] == 0xbf.toByte()
    // GB18030 also covers GBK. An explicit UTF-8 BOM takes precedence over encoding detection.
    val charsets = if (hasUtf8Bom) listOf(Charsets.UTF_8) else listOf(Charsets.UTF_8, Charset.forName("GB18030"))
    var firstValidationError: IllegalArgumentException? = null
    for (charset in charsets) {
        val text = try {
            charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            continue
        }
        if (text.any { it == '\uFFFD' || (Character.isISOControl(it) && it !in "\t\r\n") }) continue
        try {
            return attachFieldRetention(text, parseDatasetCsv(text, expectedCaseKey))
        } catch (error: IllegalArgumentException) {
            if (firstValidationError == null) firstValidationError = error
        }
    }
    throw firstValidationError ?: IllegalArgumentException("无法解码所选 CSV。请使用 UTF-8、GB18030 或 GBK 编码。")
}

fun exportDatasetCsvIncludingFieldRetention(dataset: FormulationDataset): String {
    val csv = exportDatasetCsv(dataset)
    if (FIELD_RETENTION_PCT in dataset.case.allObjectives || dataset.rows.none { FIELD_RETENTION_PCT in it.objectives }) return csv
    return buildString {
        var copied = 0
        for ((index, record) in csv.records().withIndex()) {
            append(csv, copied, record.end)
            append(',')
            val value = if (index == 0) FIELD_RETENTION_PCT else dataset.rows[index - 1].objectives[FIELD_RETENTION_PCT]
            append(value?.toString().orEmpty())
            copied = record.end
        }
        append(csv, copied, csv.length)
    }
}

private fun attachFieldRetention(csv: String, dataset: FormulationDataset): FormulationDataset {
    val records = csv.records().iterator()
    val header = records.next().cells
    val column = header.indexOfFirst { it.trim().equals(FIELD_RETENTION_PCT, ignoreCase = true) }
    if (column < 0) return dataset
    return dataset.copy(rows = dataset.rows.map { row ->
        val text = records.next().cells[column].trim()
        if (text.isEmpty()) {
            row
        } else {
            val value = text.takeIf(csvDecimal::matches)?.toDoubleOrNull()
            require(value != null && value > 0.0 && value <= 100.0) {
                "试验 ${row.runId} 的田间实测滞留率须大于 0 且不超过 100%。"
            }
            row.copy(objectives = row.objectives + (FIELD_RETENTION_PCT to value))
        }
    })
}

private data class CsvRecord(val cells: List<String>, val end: Int)

/** Reads records already validated by the core parser and retains offsets for lossless export. */
private fun String.records(): Sequence<CsvRecord> = sequence {
    var row = mutableListOf<String>()
    val cell = StringBuilder()
    var quoted = false
    var offset = if (startsWith('\uFEFF')) 1 else 0
    while (offset < length) {
        val at = offset
        val character = this@records[offset++]
        when {
            character == '"' && quoted && offset < length && this@records[offset] == '"' -> {
                cell.append('"')
                offset++
            }
            character == '"' -> quoted = !quoted
            quoted -> cell.append(character)
            character == ',' -> {
                row.add(cell.toString())
                cell.clear()
            }
            character == '\r' || character == '\n' -> {
                row.add(cell.toString())
                if (row.any(String::isNotBlank)) yield(CsvRecord(row, at))
                row = mutableListOf()
                cell.clear()
                if (character == '\r' && offset < length && this@records[offset] == '\n') offset++
            }
            else -> cell.append(character)
        }
    }
    row.add(cell.toString())
    if (row.any(String::isNotBlank)) yield(CsvRecord(row, length))
}
