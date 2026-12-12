package com.leafdrop.ai.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import com.leafdrop.ai.core.CapturePerspectiveMode
import com.leafdrop.ai.core.ContactAngleResult
import com.leafdrop.ai.core.Point2D
import com.leafdrop.ai.core.RgbImage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

fun decodeUriToRgbImage(context: Context, uri: Uri, maxLongEdge: Int = 1280): RgbImage {
    require(maxLongEdge > 0) { "图像长边上限须大于零。" }
    fun openImage(): InputStream = context.contentResolver.openInputStream(uri)?.buffered()
        ?: throw IOException("无法打开所选图片。")
    try {
        val orientation = openImage().use {
            ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }
        val bitmap = decodeSampledBitmap(maxLongEdge) { options ->
            openImage().use { BitmapFactory.decodeStream(it, null, options) }
        }
        return readAndRecycleBitmap(bitmap, exifTransform(orientation), maxLongEdge)
    } catch (error: SecurityException) {
        throw IOException("无法读取所选图片的权限，请重新选择。", error)
    } catch (error: OutOfMemoryError) {
        throw IOException("内存不足，无法解码该图片，请尝试较低分辨率的图片。", error)
    } catch (error: IOException) {
        throw IOException("无法定位或读取图片数据。请将图片保存到本机，再选择完整的 JPEG、PNG 或 WebP 文件。", error)
    }
}

internal fun decodeJpegToRgbImage(jpeg: ByteArray, rotationDegrees: Int, maxLongEdge: Int = 1280): RgbImage {
    val bitmap = decodeSampledBitmap(maxLongEdge) { options ->
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options)
    }
    val transform = Matrix().apply { setRotate(rotationDegrees.toFloat()) }
    return readAndRecycleBitmap(bitmap, transform, maxLongEdge)
}

private inline fun decodeSampledBitmap(
    maxLongEdge: Int,
    decode: (BitmapFactory.Options) -> Bitmap?,
): Bitmap {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    decode(options)
    check(options.outWidth > 0 && options.outHeight > 0) { "未识别到有效图像，请检查文件格式是否受支持。" }
    val longEdge = maxOf(options.outWidth, options.outHeight)
    var sampleSize = 1
    while (longEdge.toLong() >= 2L * sampleSize * maxLongEdge) sampleSize *= 2
    options.inJustDecodeBounds = false
    options.inPreferredConfig = Bitmap.Config.ARGB_8888
    options.inSampleSize = sampleSize
    return decode(options) ?: throw IOException("图片数据损坏或格式暂不支持。")
}

private fun exifTransform(orientation: Int) = Matrix().apply {
    when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> setScale(-1f, 1f)
        ExifInterface.ORIENTATION_ROTATE_180 -> setRotate(180f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> setScale(1f, -1f)
        ExifInterface.ORIENTATION_TRANSPOSE -> {
            setRotate(90f)
            postScale(-1f, 1f)
        }
        ExifInterface.ORIENTATION_ROTATE_90 -> setRotate(90f)
        ExifInterface.ORIENTATION_TRANSVERSE -> {
            setRotate(-90f)
            postScale(-1f, 1f)
        }
        ExifInterface.ORIENTATION_ROTATE_270 -> setRotate(-90f)
    }
}

private fun readAndRecycleBitmap(bitmap: Bitmap, transform: Matrix, maxWidth: Int, maxHeight: Int = maxWidth): RgbImage {
    var transformed = bitmap
    try {
        val bounds = RectF(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat())
        transform.mapRect(bounds)
        val factor = minOf(maxWidth / bounds.width(), maxHeight / bounds.height())
        if (factor < 1f) {
            transform.postScale(maxOf(factor, 1f / bounds.width()), maxOf(factor, 1f / bounds.height()))
        }
        if (!transform.isIdentity) {
            transformed = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, transform, true)
        }
        return bitmapToRgbImage(transformed)
    } finally {
        if (transformed !== bitmap) transformed.recycle()
        bitmap.recycle()
    }
}

fun bitmapToRgbImage(bitmap: Bitmap): RgbImage {
    val readable = if (bitmap.config == Bitmap.Config.HARDWARE) {
        checkNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, false)) { "无法读取硬件位图像素。" }
    } else {
        bitmap
    }
    try {
        val width = readable.width
        val height = readable.height
        val pixels = IntArray(Math.multiplyExact(width, height))
        readable.getPixels(pixels, 0, width, 0, 0, width, height)
        return RgbImage(width, height, pixels)
    } finally {
        if (readable !== bitmap) readable.recycle()
    }
}

fun rgbImageToBitmap(image: RgbImage): Bitmap =
    Bitmap.createBitmap(image.pixels, image.width, image.height, Bitmap.Config.ARGB_8888)

fun renderAnnotatedBitmap(result: ContactAngleResult): Bitmap {
    val image = result.rotatedImage
    val bitmap = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
    bitmap.setPixels(image.pixels, 0, image.width, 0, 0, image.width, image.height)
    val canvas = Canvas(bitmap)
    val scale = minOf(bitmap.width, bitmap.height) / 480f

    val contour = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF36FC28.toInt() }
    if (result.perspectiveMode == CapturePerspectiveMode.TOP_DOWN_FALLBACK) {
        val outline = Path()
        val first = result.contourPoints.first()
        outline.moveTo(first.x.toFloat(), first.y.toFloat())
        for (index in 1 until result.contourPoints.size) {
            val point = result.contourPoints[index]
            outline.lineTo(point.x.toFloat(), point.y.toFloat())
        }
        outline.close()
        contour.style = Paint.Style.STROKE
        contour.strokeWidth = (2.4f * scale).coerceAtLeast(1.5f)
        contour.strokeJoin = Paint.Join.ROUND
        canvas.drawPath(outline, contour)
        drawImageLabel(canvas, listOf("Top-down view (No side θ)"), scale)
        return bitmap
    }

    val baseline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF00E1EB.toInt()
        strokeWidth = (2.4f * scale).coerceAtLeast(2f)
    }
    val baselineY = result.baselineYPx.toFloat()
    canvas.drawLine(0f, baselineY, bitmap.width.toFloat(), baselineY, baseline)

    val contourRadius = (1.25f * scale).coerceAtLeast(0.65f)
    result.contourPoints.forEach { point ->
        canvas.drawCircle(point.x.toFloat(), point.y.toFloat(), contourRadius, contour)
    }

    val tangent = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF980F.toInt()
        strokeWidth = (2.5f * scale).coerceAtLeast(2f)
        strokeCap = Paint.Cap.ROUND
    }
    val rayLength = (0.48 * result.dropHeightPx).coerceIn(12.0, 78.0)
    fun drawTangent(point: Point2D, direction: Point2D) {
        val x = point.x.toFloat()
        val y = point.y.toFloat()
        canvas.drawLine(
            x, y, (point.x + direction.x * rayLength).toFloat(),
            (point.y + direction.y * rayLength).toFloat(), tangent,
        )
        canvas.drawCircle(x, y, (3.7f * scale).coerceAtLeast(2.5f), tangent)
    }
    drawTangent(result.leftContactPx, result.leftTangent)
    drawTangent(result.rightContactPx, result.rightTangent)
    val sides = String.format(Locale.ROOT, "θL %.2f°   θR %.2f°", result.thetaLeft, result.thetaRight)
    val summary = String.format(Locale.ROOT, "θavg %.2f°   Roll %+.2f°", result.thetaAvg, result.orientationCorrectionDeg)
    val labels = buildList {
        add(sides)
        add(summary)
        result.apparentThetaAvg?.let { apparent ->
            add(String.format(Locale.ROOT, "Pitch %+.1f°   Apparent θ %.2f°", result.estimatedPitchDeg, apparent))
        }
    }
    drawImageLabel(canvas, labels, scale)
    return bitmap
}

private fun drawImageLabel(canvas: Canvas, lines: List<String>, scale: Float) {
    val margin = (12f * scale).coerceAtLeast(1f)
    val padding = (9f * scale).coerceAtLeast(1f)
    val availableWidth = (canvas.width - 2 * (margin + padding)).coerceAtLeast(1f)
    val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF4FFFB.toInt()
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textSize = (17f * scale).coerceAtLeast(10f)
    }
    val originalWidth = lines.maxOf { label.measureText(it) }
    label.textSize *= minOf(1f, availableWidth / originalWidth)
    val metrics = label.fontMetrics
    val lineHeight = metrics.descent - metrics.ascent
    val background = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE6102A2C.toInt() }
    val width = lines.maxOf { label.measureText(it) } + 2 * padding
    val height = lines.size * lineHeight + 2 * padding
    val radius = (6f * scale).coerceAtLeast(1f)
    canvas.drawRoundRect(margin, margin, margin + width, margin + height, radius, radius, background)
    val firstBaseline = margin + padding - metrics.ascent
    lines.forEachIndexed { index, text ->
        canvas.drawText(text, margin + padding, firstBaseline + index * lineHeight, label)
    }
}

fun rgbImageToPngBytes(image: RgbImage): ByteArray {
    val bitmap = rgbImageToBitmap(image)
    try {
        return bitmapToPngBytes(bitmap)
    } finally {
        bitmap.recycle()
    }
}

fun bitmapToPngBytes(bitmap: Bitmap): ByteArray {
    val readable = if (bitmap.config == Bitmap.Config.HARDWARE) {
        checkNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, false)) { "无法读取硬件位图以生成 PNG。" }
    } else {
        bitmap
    }
    try {
        return ByteArrayOutputStream().use {
            check(readable.compress(Bitmap.CompressFormat.PNG, 100, it)) { "无法编码 PNG 图片。" }
            it.toByteArray()
        }
    } finally {
        if (readable !== bitmap) readable.recycle()
    }
}

fun extractVideoFrames(
    context: Context,
    uri: Uri,
    sampleFps: Double = 2.0,
    maxFrames: Int = 120,
    onProgress: (Int, Int) -> Unit = { _, _ -> },
): Pair<List<RgbImage>, List<Double>> {
    require(sampleFps.isFinite() && sampleFps > 0.0 && sampleFps <= 1_000_000.0) { "抽帧频率超出有效范围。" }
    require(maxFrames > 0) { "最大抽帧数须大于零。" }
    val retriever = MediaMetadataRetriever()
    try {
        try {
            retriever.setDataSource(context, uri)
        } catch (error: Exception) {
            throw IOException("无法打开视频，请重新选择本机可播放的视频文件。", error)
        }
        check(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes") {
            "所选文件没有可分析的视频轨。"
        }
        val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull()?.takeIf { it > 0 }
            ?: throw IOException("无法读取视频时长，请选择时长大于 0 秒的完整视频。")
        val intervalMs = 1000.0 / sampleFps
        val count = minOf(ceil(durationMs / intervalMs).toInt().coerceAtLeast(1), maxFrames)
        val runtime = Runtime.getRuntime()
        val remainingHeap = (runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())).coerceAtLeast(0L)
        // 为拟合过程和解码缓冲预留堆空间，长视频等比例降低所有帧的解析度。
        val retainedBudget = minOf(96L * 1024 * 1024, remainingHeap / 3)
        val factor = sqrt(retainedBudget.toDouble() / (count * 4.0 * 960 * 720)).coerceAtMost(1.0)
        check(factor >= 1 / 15.0) { "视频抽帧所需内存过多，请缩短视频或降低抽帧频率。" }
        val boxWidth = (960 * factor).roundToInt()
        val boxHeight = (720 * factor).roundToInt()

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) {
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toLongOrNull()
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toLongOrNull()
            check(width != null && height != null && width > 0 && height > 0 &&
                width.toDouble() * height <= remainingHeap / 12.0) {
                "当前系统无法安全解码此分辨率，请改用较低分辨率的视频。"
            }
        }

        val frames = ArrayList<RgbImage>(count)
        val timestamps = ArrayList<Double>(count)
        onProgress(0, count)
        repeat(count) { index ->
            val timeUs = if (index == 0) 0L else (index * intervalMs * 1000).roundToLong()
            val bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST, boxWidth, boxHeight)
            } else {
                retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
            }
            if (bitmap != null) {
                val frame = readAndRecycleBitmap(bitmap, Matrix(), boxWidth, boxHeight)
                frames.add(frame)
                timestamps.add(timeUs / 1_000_000.0)
            }
            onProgress(index + 1, count)
        }
        check(frames.isNotEmpty()) { "视频未能解码出任何帧，请改用可播放的 MP4 视频。" }
        return frames to timestamps
    } catch (error: OutOfMemoryError) {
        throw IOException("内存不足，无法抽取视频帧。请缩短视频或降低视频分辨率。", error)
    } finally {
        runCatching { retriever.release() }
    }
}
