package com.leafdrop.ai.ui.screens

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import android.util.Base64
import java.io.ByteArrayOutputStream
import com.leafdrop.ai.core.*
import java.util.Locale
import kotlinx.coroutines.*

private fun Double.f() = String.format(Locale.ROOT,"%.3f",this)

private fun mark(r: SprayResult, excluded: Set<Int>, stats: SprayStats): Bitmap {
    val w = r.source.width
    val h = r.source.height
    val pixels = r.source.pixels.copyOf()
    for (i in pixels.indices) {
        val id = r.ids[i]
        val edge = id>0 && id !in excluded && (r.ids[i-1]!=id || r.ids[i+1]!=id ||
            r.ids[i-w]!=id || r.ids[i+w]!=id)
        pixels[i] = when {
            edge -> Color.YELLOW
            r.leaf[i] -> pixels[i] or Color.BLACK
            else -> ((pixels[i] and 0xfcfcfc) ushr 2) or Color.BLACK
        }
    }
    val bmp = Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
    bmp.setPixels(pixels,0,w,0,0,w,h)
    val canvas = Canvas(bmp)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = (w/65f).coerceIn(10f,18f)
        textAlign = Paint.Align.CENTER
        color = Color.WHITE
        setShadowLayer(2f,1f,1f,Color.BLACK)
    }
    stats.spots.forEachIndexed { i, s ->
        canvas.drawText((i+1).toString(),s.x.toFloat(),s.y.toFloat()+3f,paint)
    }
    return bmp
}

data class SprayView(val result: SprayResult, val excluded: Set<Int>, val stats: SprayStats, val overlay: Bitmap)

class SprayController(private val viewModelScope: CoroutineScope) {
    private var trials = emptyList<SprayTrial>()
    private var demo = false
    fun report(): String {
        val v = requireNotNull(current) { "请先在拍测页单拍或选择绿叶照片。" }
        check(!busy) { "请等待照片分析完成。" }
        return v.result.describe(v.stats,trials,pxPerMm,demo,reference)
    }
    var current by mutableStateOf<SprayView?>(null)
    var reference by mutableStateOf<SprayReference?>(null)
    var busy by mutableStateOf(false)
    var message by mutableStateOf("尽量垂直拍摄单片绿叶，背景用非绿色。")
    var cut by mutableStateOf("26")
    var minimum by mutableStateOf("20")
    var scale by mutableStateOf("")
    val pxPerMm get() = scale.toDoubleOrNull()?.takeIf { it in 0.001..100000.0 } ?: 0.0

    private fun work(task: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = "处理中…"
        viewModelScope.launch {
            try {
                task()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = "操作失败。"+e.message.orEmpty()
            } catch (_: OutOfMemoryError) {
                message = "可用内存不足，请先裁剪照片。"
            } finally {
                busy = false
            }
        }
    }

    private suspend fun show(result: SprayResult, excluded: Set<Int>) {
        current = withContext(Dispatchers.Default) {
            val stats = result.summary(excluded)
            SprayView(result,excluded,stats,mark(result,excluded,stats))
        }
        message = "触点落在候选内部可排除误检。重检将清空排除记录。"
    }

    fun clearPhoto() {
        current = null
        scale = ""
        trials = emptyList()
    }

    suspend fun analyze(input: RgbImage, example: Boolean, recheck: Boolean = false) {
        val threshold = if (example && !recheck) 26 else cut.toIntOrNull()?.takeIf { it in 1..100 } ?: if (recheck) 0 else 26
        val area = if (example && !recheck) 20 else minimum.toIntOrNull()?.takeIf { it in 1..input.pixels.size } ?: if (recheck) 0 else 20
        val result = withContext(Dispatchers.Default) { SprayDetector(input).scan(threshold,area) }
        val checks = withContext(Dispatchers.Default) { result.sensitivity() }
        show(result,emptySet())
        trials = checks
        demo = example
        cut = threshold.toString()
        minimum = area.toString()
    }

    fun inspect() = work {
        analyze(requireNotNull(current).result.source,demo,true)
    }

    fun review(id: Int) {
        val v = current ?: return
        if (id>0 && id !in v.excluded) work { show(v.result,v.excluded+id) }
        if (id<0 && v.excluded.isNotEmpty()) work { show(v.result,v.excluded-v.excluded.last()) }
    }

    fun html(context: Context, uri: Uri) {
        val v = current ?: return
        if (busy) return
        val text = report()
        work {
            withContext(Dispatchers.IO) {
                val bytes = ByteArrayOutputStream()
                check(v.overlay.compress(Bitmap.CompressFormat.PNG,100,bytes))
                val encoded = Base64.encodeToString(bytes.toByteArray(),Base64.NO_WRAP)
                val page = """<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width">
                    <title>LeafDrop AI 雾滴分析</title><style>body{max-width:850px;margin:auto;padding:20px;font:17px/1.7 sans-serif;color:#103f38}img{max-width:100%}article{white-space:pre-wrap}</style>
                    <h1>LeafDrop AI · 叶面雾滴分析</h1><img alt="候选编号" src="data:image/png;base64,$encoded"><article>$text</article>"""
                requireNotNull(context.contentResolver.openOutputStream(uri)).use { it.write(page.toByteArray()) }
            }
            message = "已保存图文报告。"
        }
    }

    fun pin() {
        val v = current ?: return
        reference = v.result.reference(v.stats,pxPerMm,demo)
    }

    fun save(context: Context, uri: Uri, png: Boolean) = work {
        val v = requireNotNull(current)
        val units = pxPerMm
        withContext(Dispatchers.IO) {
            requireNotNull(context.contentResolver.openOutputStream(uri)).use {
                if (png) check(v.overlay.compress(Bitmap.CompressFormat.PNG,100,it))
                else it.write(("\uFEFF"+v.result.csv(v.stats,units)).toByteArray())
            }
        }
        message = "已保存。"
    }
}

internal fun exampleLeaf(): RgbImage {
    val w = 600
    val h = 360
    val disks = listOf(Triple(120,150,13), Triple(200,105,17), Triple(280,200,22),
        Triple(395,228,18), Triple(476,144,14), Triple(204,252,12))
    return RgbImage(w,h,IntArray(w*h) {
        val x = it%w
        val y = it/w
        when {
            disks.any { (a,b,r) -> (x-a)*(x-a)+(y-b)*(y-b)<=r*r } -> 0xb2eba2
            (x-300)*(x-300)/78400.0 + (y-180)*(y-180)/24964.0 <= 1 -> 0x3e872b
            else -> 0x1e1914
        }
    })
}

@Composable
fun SprayResults(vm: SprayController, onAgent: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    if (confirm) AlertDialog(onDismissRequest={confirm=false},
        title={Text("Agent 解读")}, text={Text("向已配置模型发送本次统计摘要和解读要求？不发送原图、路径或历史对话。")},
        confirmButton={TextButton({confirm=false;onAgent()}) { Text("发送摘要") }},
        dismissButton={TextButton({confirm=false}) { Text("取消") }})
    val context = LocalContext.current.applicationContext
    val html = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/html")) {
        if (it!=null) vm.html(context,it)
    }
    val csv = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) {
        if (it!=null) vm.save(context,it,false)
    }
    val png = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")) {
        if (it!=null) vm.save(context,it,true)
    }
    val v = vm.current
    Text("叶面雾滴 · 拍测结果",style=MaterialTheme.typography.titleMedium)
    if (v!=null) {
        val s = v.stats
        val r = v.result
        val w = r.source.width
        val h = r.source.height
        Text("候选 ${s.spots.size} 处   投影覆盖 ${s.cover.f()}%",style=MaterialTheme.typography.titleLarge,
            modifier=Modifier.testTag("spray-result"))
        Text("格间 CV " + (s.cv?.let { it.f()+"%" } ?: "—") + "    密度 " +
             (10000.0*s.spots.size/r.leafArea).f() + " 处/万叶区像素")
        Text(vm.message)
        Image(v.overlay.asImageBitmap(),"叶区与候选编号",Modifier.fillMaxWidth()
            .aspectRatio(w.toFloat()/h).pointerInput(v) {
                detectTapGestures {
                    val x = (it.x*w/size.width).toInt().coerceIn(0,w-1)
                    val y = (it.y*h/size.height).toInt().coerceIn(0,h-1)
                    vm.review(r.ids[y*w+x])
                }
            })
        Text("分析图 ${w}×${h} px，亮度差 ${r.threshold}，最小面积 ${r.minimum} px²，已排除 ${v.excluded.size} 处")
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            OutlinedButton({ vm.review(-1) },enabled=!vm.busy && v.excluded.isNotEmpty()) { Text("撤销排除") }
            OutlinedButton({ vm.pin() },enabled=!vm.busy) { Text("设为对照") }
        }
        if (!vm.busy) {
            val analysis = vm.report()
            if (vm.reference!=null) Text(analysis.lines().first { it.startsWith("对照") })
            Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                Button({ confirm=true },Modifier.testTag("spray-agent")) { Text("Agent 解读") }
                OutlinedButton({ expanded=!expanded },Modifier.testTag("spray-report")) { Text(if (expanded) "收起分析" else "完整分析") }
            }
            TextButton({ html.launch("LeafDrop-report.html") }) { Text("保存图文报告 HTML") }
            if (expanded) Text(analysis)
        }
    }
    Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        OutlinedTextField(vm.cut,{ vm.cut=it },Modifier.weight(1f),enabled=!vm.busy,
            label={ Text("亮度差 1–100") },singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number))
        OutlinedTextField(vm.minimum,{ vm.minimum=it },Modifier.weight(1f),enabled=!vm.busy,
            label={ Text("最小面积 px²") },singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number))
    }
    Button({ vm.inspect() },enabled=!vm.busy && v!=null) { Text("重新检测") }
    if (v!=null) {
        val s = v.stats
        val scale = vm.pxPerMm
        OutlinedTextField(vm.scale,{ vm.scale=it },label={ Text("分析像素/mm（未标定留空）") },
            singleLine=true,isError=vm.scale.isNotBlank() && scale==0.0,
            keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal))
        val unit = if (scale>0) "mm" else "px"
        Text("投影等效直径 P10 / P50 / P90（$unit）\n"+
            s.sizes(scale).joinToString(" / ") { it.f() }.ifEmpty { "—" })
        Text("九格覆盖率（%）  格间 CV（%） ${s.cv?.f() ?: "—"}\n"+
            s.cells.chunked(3).joinToString("\n") { row -> row.joinToString("     ") { it?.f() ?: "—" } })
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            OutlinedButton({ png.launch("LeafDrop.png") },enabled=!vm.busy) { Text("保存 PNG") }
            OutlinedButton({ csv.launch("LeafDrop.csv") },enabled=!vm.busy) { Text("导出 CSV") }
        }
    }
    Text("暗区不计入。低亮度差可检出较弱亮斑。叶脉、高光和重叠可能造成误检或漏检。仅估算投影，不测接触角，不写入配方表。")
}
