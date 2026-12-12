package com.leafdrop.ai.core

import kotlin.math.*

enum class PhotoMode(val title: String) {
    AUTO("自动识别"), SPRAY("叶面雾滴"), ANGLE("侧视测角");

    fun useSpray(image: RgbImage): Boolean {
        if (this != AUTO) return this == SPRAY
        var green = 0
        var samples = 0
        for (y in 0 until image.height step 4) for (x in 0 until image.width step 4) {
            val p = image.pixels[y*image.width+x]
            val g = (p ushr 8) and 255
            if (g>=40 && g-((p ushr 16) and 255)>=6 && g-(p and 255)>=12) green++
            samples++
        }
        return green >= samples * .12
    }
}

data class Spot(val area: Int, val x: Double, val y: Double) {
    val diameter get() = sqrt(4.0 * area / PI)
}

data class SprayStats(
    val spots: List<Spot>, val cover: Double, val cells: List<Double?>, val cv: Double?,
) {
    fun sizes(scale: Double): List<Double> {
        val values = spots.map { it.diameter / (if (scale > 0) scale else 1.0) }.sorted()
        if (values.isEmpty()) return emptyList()
        return listOf(1,5,9).map { values[round(values.lastIndex * it / 10.0).toInt()] }
    }
}

class SprayResult(
    val source: RgbImage, val leaf: BooleanArray, val ids: IntArray, val spots: List<Spot>,
    val threshold: Int, val minimum: Int,
) {
    val leafArea = leaf.count { it }

    fun summary(excluded: Set<Int>): SprayStats {
        val totals = IntArray(9)
        val covered = IntArray(9)
        val w = source.width
        val h = source.height
        for (i in leaf.indices) {
            if (!leaf[i]) continue
            val j = ((i / w + 1) * 3 - 1) / h * 3 + ((i % w + 1) * 3 - 1) / w
            totals[j]++
            if (ids[i] > 0 && ids[i] !in excluded) covered[j]++
        }
        val cells = totals.indices.map {
            if (totals[it] < leaf.size / 90.0) null else covered[it] * 100.0 / totals[it]
        }
        val valid = cells.filterNotNull()
        val mean = valid.average()
        val cv = if (valid.size > 1 && mean > 0)
            sqrt(valid.map { (it - mean).pow(2) }.average()) * 100 / mean else null
        return SprayStats(spots.filterIndexed { index, _ -> index + 1 !in excluded },
            100.0 * covered.sum() / leafArea, cells, cv)
    }

    fun csv(summary: SprayStats, scale: Double) = buildString {
        appendLine("分析宽px,分析高px,亮度阈值,最小面积px²,叶区px²,候选数,投影覆盖率%,格间CV%,分析px/mm")
        appendLine(listOf(source.width, source.height, threshold, minimum, leafArea,
            summary.spots.size, summary.cover, summary.cv ?: "", scale.takeIf { it>0 } ?: "").joinToString(","))
        appendLine("九格覆盖率%," + summary.cells.joinToString(",") { it?.toString().orEmpty() })
        appendLine("编号,面积px²,中心X,中心Y,投影等效直径px,投影等效直径mm")
        summary.spots.forEachIndexed { i, s ->
            appendLine(listOf(i+1, s.area, s.x, s.y, s.diameter,
                if (scale>0) s.diameter/scale else "").joinToString(","))
        }
    }
}

/** 8-connected leaf/spot labels, 4-connected exterior, local contrast on leaf pixels only. */
class SprayDetector(private val src: RgbImage) {
    private val w = src.width
    private val h = src.height
    private val n = src.pixels.size
    init { require(min(w,h)>=24 && max(w,h)<=1280) { "请使用长边不超过 1280、短边至少 24 像素的分析图。" } }
    private val queue = IntArray(n)

    private fun flood(mask: BooleanArray, seed: Int, diagonal: Boolean): Int {
        var head = 0
        var end = 1
        queue[0] = seed
        mask[seed] = false
        while (head < end) {
            val p = queue[head++]
            val x = p % w
            val y = p / w
            for (yy in max(0,y-1)..min(h-1,y+1)) for (xx in max(0,x-1)..min(w-1,x+1)) {
                if (!diagonal && xx != x && yy != y) continue
                val i = yy*w + xx
                if (mask[i]) {
                    mask[i] = false
                    queue[end++] = i
                }
            }
        }
        return end
    }

    private fun fillHoles(mask: BooleanArray) {
        val gaps = BooleanArray(n) { !mask[it] }
        fun edge(i: Int) { if (gaps[i]) flood(gaps,i,false) }
        for (x in 0 until w) { edge(x); edge(n-w+x) }
        for (y in 0 until h) { edge(y*w); edge(y*w+w-1) }
        for (i in 0 until n) if (gaps[i]) mask[i] = true
    }

    private fun leafMask(): BooleanArray {
        val green = BooleanArray(n) {
            val p = src.pixels[it]
            val g = p ushr 8 and 255
            g>=40 && g-(p ushr 16 and 255)>=6 && g-(p and 255)>=12
        }
        val best = IntArray(n)
        var largest = 0
        for (i in green.indices) if (green[i]) {
            val count = flood(green,i,true)
            if (count>largest) {
                queue.copyInto(best,0,0,count)
                largest = count
            }
        }
        require(largest>=n*.03) { "未找到足够大的绿色叶区，请裁出单片绿叶并改善光照。" }
        for (i in 0 until largest) green[best[i]] = true
        fillHoles(green)
        return green
    }

    private fun brightMask(leaf: BooleanArray, threshold: Int): BooleanArray {
        val stride = w+1
        val intensity = IntArray(n) {
            val p = src.pixels[it]
            (3*(p ushr 16 and 255)+6*(p ushr 8 and 255)+(p and 255))/10
        }
        val light = IntArray(stride*(h+1))
        val area = IntArray(light.size)
        for (i in 0 until n) {
            val j = i+i/w+stride+1
            light[j] = light[j-1]+light[j-stride]-light[j-stride-1]+if (leaf[i]) intensity[i] else 0
            area[j] = area[j-1]+area[j-stride]-area[j-stride-1]+if (leaf[i]) 1 else 0
        }
        val r = max(9,max(w,h)/28)
        val mask = BooleanArray(n)
        for (i in 0 until n) if (leaf[i]) {
            val x = i%w
            val y = i/w
            val l = max(0,x-r)
            val right = min(w,x+r+1)
            val t = max(0,y-r)*stride
            val b = min(h,y+r+1)*stride
            val sum = light[b+right]-light[b+l]-light[t+right]+light[t+l]
            val count = area[b+right]-area[b+l]-area[t+right]+area[t+l]
            mask[i] = (intensity[i]-threshold)*count>=sum
        }
        fillHoles(mask)
        for (i in 0 until n) if (!leaf[i]) mask[i] = false
        return mask
    }

    fun scan(threshold: Int = 26, minimum: Int = 20): SprayResult {
        require(threshold in 1..100 && minimum in 1..n) { "请检查亮度差与最小面积。" }
        val leaf = leafMask()
        val bright = brightMask(leaf,threshold)
        val spots = mutableListOf<Spot>()
        val ids = IntArray(n)
        for (i in 0 until n) if (bright[i]) {
            val count = flood(bright,i,true)
            if (count<minimum || count>n*.035) continue
            var left = w
            var right = 0
            var top = h
            var bottom = 0
            var sx = 0.0
            var sy = 0.0
            for (j in 0 until count) {
                val x = queue[j]%w
                val y = queue[j]/w
                sx+=x
                sy+=y
                left=min(left,x)
                right=max(right,x)
                top=min(top,y)
                bottom=max(bottom,y)
            }
            val dx = right-left+1
            val dy = bottom-top+1
            if (min(dx,dy)<3 || max(dx,dy)>2.7*min(dx,dy) || count<.38*dx*dy) continue
            if (left==0 || right==w-1 || top==0 || bottom==h-1) continue
            spots.add(Spot(count,sx/count,sy/count))
            for (j in 0 until count) ids[queue[j]]=spots.size
        }
        return SprayResult(src,leaf,ids,spots,threshold,minimum)
    }
}
