package com.leafdrop.ai.data

import com.leafdrop.ai.core.CalibrationResult
import com.leafdrop.ai.core.PhysicalPair
import com.leafdrop.ai.core.safeCsvCell

fun exportDualCalibrationCsv(targets: CalibrationResult?, pairs: List<PhysicalPair>): String = buildString {
    fun row(vararg cells: Any?) {
        append(cells.joinToString(",") { safeCsvCell(it) })
        append("\r\n")
    }

    row(
        "标定类型", "表面或样品", "标准或商用仪器接触角 (°)", "LeafDrop 接触角 (°)",
        "误差 (°)", "绝对误差 (°)", "设定基线倾角 (°)", "实测基线倾角 (°)",
        "圆拟合角 (°)", "高宽法角 (°)", "多项式平均角 (°)", "备注",
    )
    for (record in targets?.records.orEmpty()) {
        row(
            "软件几何靶标", null, record.trueAngleDeg, record.measuredAngleDeg,
            record.errorDeg, record.absErrorDeg, record.tiltDeg, record.measuredTiltDeg,
            record.thetaCircle, record.thetaHeightWidth, record.thetaPolyAvg, null,
        )
    }
    for (pair in pairs) {
        val error = pair.leafdropAngleDeg - pair.referenceAngleDeg
        row(
            "实体表面对照", pair.surface, pair.referenceAngleDeg, pair.leafdropAngleDeg,
            error, kotlin.math.abs(error), null, null, null, null, null, pair.notes,
        )
    }
}
