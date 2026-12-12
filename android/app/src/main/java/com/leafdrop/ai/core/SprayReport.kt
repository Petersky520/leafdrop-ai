package com.leafdrop.ai.core

import java.util.Locale

data class SprayTrial(val threshold: Int, val count: Int, val cover: Double)
data class SprayReference(val count: Int, val cover: Double, val settings: List<Any>)

private fun Double.fmt() = String.format(Locale.ROOT, "%.3f", this)

fun SprayResult.sensitivity(): List<SprayTrial> {
    return listOf((threshold-5).coerceAtLeast(1),threshold,(threshold+5).coerceAtMost(100)).distinct().map {
        val sample = if (it == threshold) this else SprayDetector(source).scan(it, minimum)
        val stats = sample.summary(emptySet())
        SprayTrial(it,stats.spots.size,stats.cover)
    }
}

fun SprayResult.reference(stats: SprayStats, scale: Double, demo: Boolean) =
    SprayReference(stats.spots.size,stats.cover,listOf(source.width,source.height,threshold,minimum,scale,demo))

fun SprayResult.describe(
    s: SprayStats, trials: List<SprayTrial>, scale: Double, demo: Boolean, ref: SprayReference?,
): String = buildString {
    val n = s.spots.size
    appendLine(if (demo) "合成示例" else "导入照片")
    appendLine("分析图 ${source.width}×${source.height} px，叶区 $leafArea px²。亮度差 $threshold，最小面积 $minimum px²，手动排除 ${spots.size-n} 处。")
    appendLine("保留候选 $n 处，投影覆盖 ${s.cover.fmt()}%，每万叶区像素 ${(10000.0*n/leafArea).fmt()} 处。")
    if (scale>0) {
        appendLine("标尺 $scale px/mm，叶区投影面积 ${(leafArea/scale/scale).fmt()} mm²，密度 ${(n*scale*scale/leafArea).fmt()} 处/mm²。")
    } else appendLine("未标定，仅报告像素尺寸。")
    if (n>0) {
        val unit = if (scale>0) "mm" else "px"
        val ds = s.spots.map { it.diameter / if (scale>0) scale else 1.0 }
        appendLine("投影等效直径 P10 / P50 / P90 为 "+s.sizes(scale).joinToString(" / ") { it.fmt() }+" $unit。")
        appendLine("均值 ${ds.average().fmt()} $unit，范围 ${ds.min().fmt()}–${ds.max().fmt()} $unit。")
    } else appendLine("未检出候选不表示叶面无液滴。请检查光照和分辨率。")
    val names = listOf("左上","上中","右上","左中","中心","右中","左下","下中","右下")
    appendLine("九格覆盖率（%）")
    s.cells.chunked(3).forEach { row -> appendLine(row.joinToString("    ") { it?.fmt() ?: "—" }) }
    val valid = s.cells.mapIndexedNotNull { i,c -> c?.let { names[i] to it } }
    if (s.cv!=null) {
        val hi=valid.maxBy { it.second }
        val lo=valid.minBy { it.second }
        appendLine("有效格 ${valid.size}/9，格间 CV ${s.cv.fmt()}%。")
        if (hi.second>lo.second) appendLine("最高为${hi.first} ${hi.second.fmt()}%，最低为${lo.first} ${lo.second.fmt()}%。请复核高值区反光和低值区漏检。")
        else appendLine("各有效格覆盖率相同。")
    } else appendLine("有效格不足或均值为零，无法判断均匀性。")
    appendLine("亮度差敏感性（自动检测，未扣手动排除）")
    trials.forEach { appendLine("阈值 ${it.threshold} 得 ${it.count} 处、${it.cover.fmt()}%。") }
    val spread = trials.maxOf { it.cover } - trials.minOf { it.cover }
    appendLine("覆盖率极差 ${spread.fmt()} 个百分点。")
    if (ref!=null) {
        if (ref.settings == reference(s,scale,demo).settings) {
            appendLine("对照 ${ref.count} 处、${ref.cover.fmt()}%，数量差 ${n-ref.count} 处，覆盖差 ${(s.cover-ref.cover).fmt()} 个百分点。只在同一视野与光照下比较。")
        } else appendLine("对照来源类型、分辨率、标尺或参数不一致，暂不比较。")
    }
    append("以上为绿色叶区亮斑投影估算。请核对背景叶片、反光、叶脉、水印及重叠。无法据此确定接触角、滞留量、药效或配方优劣。")
}
