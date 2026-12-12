package com.leafdrop.ai.data

import com.leafdrop.ai.core.CalibrationRecord
import com.leafdrop.ai.core.CalibrationResult
import com.leafdrop.ai.core.PhysicalPair
import org.junit.Assert.assertEquals
import org.junit.Test

class CalibrationCsvTest {
    private val header = "标定类型,表面或样品,标准或商用仪器接触角 (°),LeafDrop 接触角 (°)," +
        "误差 (°),绝对误差 (°),设定基线倾角 (°),实测基线倾角 (°)," +
        "圆拟合角 (°),高宽法角 (°),多项式平均角 (°),备注"

    @Test
    fun missingTargetsExportOnlyHeaderAndPhysicalRows() {
        val pairs = listOf(PhysicalPair("稻叶", 80.0, 78.5, "第一次测量, 样品 \"甲\""))

        val expected = "$header\r\n" +
            "实体表面对照,稻叶,80.0,78.5,-1.5,1.5,,,,,,\"第一次测量, 样品 \"\"甲\"\"\"\r\n"
        assertEquals(expected, exportDualCalibrationCsv(targets = null, pairs = pairs))
    }

    @Test
    fun exportsAllFifteenGeometricTargetsBeforePhysicalRows() {
        val records = listOf(30.0, 60.0, 90.0, 120.0, 150.0).flatMap { angle ->
            listOf(0.0, 3.0, -3.0).map { tilt ->
                CalibrationRecord(
                    trueAngleDeg = angle,
                    tiltDeg = tilt,
                    measuredAngleDeg = angle - 1.25,
                    errorDeg = -1.25,
                    absErrorDeg = 1.25,
                    measuredTiltDeg = tilt + 0.25,
                    thetaCircle = angle - 1.5,
                    thetaHeightWidth = angle + 0.25,
                    thetaPolyAvg = angle - 0.5,
                )
            }
        }
        val targets = CalibrationResult(records, maeDeg = 1.25, rmseDeg = 1.25, maxErrorDeg = 1.25, passed = true)
        val pairs = listOf(PhysicalPair("小麦叶", 105.0, 106.5, "商用仪器复测"))

        val expected = listOf(
            header,
            "软件几何靶标,,30.0,28.75,-1.25,1.25,0.0,0.25,28.5,30.25,29.5,",
            "软件几何靶标,,30.0,28.75,-1.25,1.25,3.0,3.25,28.5,30.25,29.5,",
            "软件几何靶标,,30.0,28.75,-1.25,1.25,-3.0,-2.75,28.5,30.25,29.5,",
            "软件几何靶标,,60.0,58.75,-1.25,1.25,0.0,0.25,58.5,60.25,59.5,",
            "软件几何靶标,,60.0,58.75,-1.25,1.25,3.0,3.25,58.5,60.25,59.5,",
            "软件几何靶标,,60.0,58.75,-1.25,1.25,-3.0,-2.75,58.5,60.25,59.5,",
            "软件几何靶标,,90.0,88.75,-1.25,1.25,0.0,0.25,88.5,90.25,89.5,",
            "软件几何靶标,,90.0,88.75,-1.25,1.25,3.0,3.25,88.5,90.25,89.5,",
            "软件几何靶标,,90.0,88.75,-1.25,1.25,-3.0,-2.75,88.5,90.25,89.5,",
            "软件几何靶标,,120.0,118.75,-1.25,1.25,0.0,0.25,118.5,120.25,119.5,",
            "软件几何靶标,,120.0,118.75,-1.25,1.25,3.0,3.25,118.5,120.25,119.5,",
            "软件几何靶标,,120.0,118.75,-1.25,1.25,-3.0,-2.75,118.5,120.25,119.5,",
            "软件几何靶标,,150.0,148.75,-1.25,1.25,0.0,0.25,148.5,150.25,149.5,",
            "软件几何靶标,,150.0,148.75,-1.25,1.25,3.0,3.25,148.5,150.25,149.5,",
            "软件几何靶标,,150.0,148.75,-1.25,1.25,-3.0,-2.75,148.5,150.25,149.5,",
            "实体表面对照,小麦叶,105.0,106.5,1.5,1.5,,,,,,商用仪器复测",
        ).joinToString(separator = "\r\n", postfix = "\r\n")
        assertEquals(expected, exportDualCalibrationCsv(targets, pairs))
    }

    @Test
    fun escapesSpreadsheetFormulasAndKeepsNegativeErrorsNumeric() {
        val pairs = listOf(PhysicalPair("=SUM(1,1)", 90.0, 87.5, "@CMD"))

        val expected = "$header\r\n" +
            "实体表面对照,\"'=SUM(1,1)\",90.0,87.5,-2.5,2.5,,,,,,'@CMD\r\n"
        assertEquals(expected, exportDualCalibrationCsv(targets = null, pairs = pairs))
    }
}
