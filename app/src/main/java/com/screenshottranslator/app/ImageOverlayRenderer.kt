package com.screenshottranslator.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

private data class BackgroundSample(
    val topColor: Int,
    val bottomColor: Int,
    val midColor: Int,
    val isNoisyPhoto: Boolean
)

object ImageOverlayRenderer {

    fun render(original: Bitmap, blocks: List<TranslatedBlock>): Bitmap {
        val output = original.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(output)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

        for ((index, block) in blocks.withIndex()) {
            val box = block.boundingBox
            if (box.width() <= 0 || box.height() <= 0) continue

            val sample = sampleBlockBackground(original, box)
            val (fgColor, isBold) = sampleTextStyle(original, block, sample.midColor)

            val pad = max(3f, block.medianLineHeight * 0.12f)
            val coverRect = RectF(
                (box.left - pad).coerceAtLeast(0f),
                (box.top - pad).coerceAtLeast(0f),
                (box.right + pad).coerceAtMost(output.width.toFloat()),
                (box.bottom + pad).coerceAtMost(output.height.toFloat())
            )

            if (sample.isNoisyPhoto) {
                val tinted = Color.argb(
                    225,
                    Color.red(sample.midColor),
                    Color.green(sample.midColor),
                    Color.blue(sample.midColor)
                )
                bgPaint.shader = null
                bgPaint.color = tinted
                val radius = max(6f, block.medianLineHeight * 0.25f)
                canvas.drawRoundRect(coverRect, radius, radius, bgPaint)
            } else {
                val gradient = LinearGradient(
                    0f,
                    coverRect.top,
                    0f,
                    coverRect.bottom,
                    sample.topColor,
                    sample.bottomColor,
                    Shader.TileMode.CLAMP
                )
                bgPaint.shader = gradient
                canvas.drawRoundRect(coverRect, 4f, 4f, bgPaint)
                bgPaint.shader = null
            }

            val rightLimit = findSafeRightEdge(index, blocks, output.width)
            drawBlockText(
                canvas = canvas,
                block = block,
                textColor = fgColor,
                isBold = isBold,
                useShadow = sample.isNoisyPhoto,
                bgMidColor = sample.midColor,
                rightLimit = rightLimit
            )
        }
        return output
    }

    private fun findSafeRightEdge(
        currentIdx: Int,
        blocks: List<TranslatedBlock>,
        imageWidth: Int
    ): Int {
        val current = blocks[currentIdx].boundingBox
        var rightEdge = (imageWidth - 6).coerceAtLeast(current.right)
        for ((idx, other) in blocks.withIndex()) {
            if (idx == currentIdx) continue
            val ob = other.boundingBox
            val verticallyOverlaps = ob.bottom > current.top && ob.top < current.bottom
            if (verticallyOverlaps && ob.left >= current.right) {
                rightEdge = min(rightEdge, (ob.left - 6).coerceAtLeast(current.right))
            }
        }
        return rightEdge
    }

    private fun drawBlockText(
        canvas: Canvas,
        block: TranslatedBlock,
        textColor: Int,
        isBold: Boolean,
        useShadow: Boolean,
        bgMidColor: Int,
        rightLimit: Int
    ) {
        val box = block.boundingBox
        val text = block.translatedText.trim()
        if (text.isEmpty()) return

        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = textColor
            typeface = if (isBold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            textScaleX = 1f
        }

        if (useShadow) {
            val shadowColor = if (luminance(bgMidColor) < 128.0) Color.argb(160, 0, 0, 0)
            else Color.argb(110, 255, 255, 255)
            textPaint.setShadowLayer(2.5f, 0f, 1f, shadowColor)
        }

        val maxWrapWidth = max(
            box.width(),
            min(rightLimit - box.left, (box.width() * 1.12f).toInt())
        ).coerceAtLeast(1)

        val baseSize = (block.medianLineHeight * 0.88f).coerceAtLeast(11f)
        val alignment = if (block.isCentered) Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_NORMAL

        if (block.lineBoxes.size == 1) {
            textPaint.textSize = baseSize
            val rawW = textPaint.measureText(text)
            if (rawW <= maxWrapWidth) {
                val fm = textPaint.fontMetrics
                val baseline = box.centerY() - (fm.ascent + fm.descent) / 2f
                val drawX = if (block.isCentered) {
                    box.centerX() - rawW / 2f
                } else {
                    box.left.toFloat()
                }
                canvas.drawText(text, drawX.coerceAtLeast(2f), baseline, textPaint)
                return
            }
            val scaleX = maxWrapWidth / rawW.coerceAtLeast(1f)
            if (scaleX >= 0.82f) {
                textPaint.textScaleX = scaleX
                val fm = textPaint.fontMetrics
                val baseline = box.centerY() - (fm.ascent + fm.descent) / 2f
                canvas.drawText(text, box.left.toFloat().coerceAtLeast(2f), baseline, textPaint)
                return
            }
        }

        textPaint.textScaleX = 0.96f
        val minSize = max(9f, baseSize * 0.52f)
        var size = baseSize
        var layout: StaticLayout
        val maxAllowedHeight = max(box.height() * 1.08f, block.medianLineHeight * 1.25f)

        while (true) {
            textPaint.textSize = size
            layout = StaticLayout.Builder
                .obtain(text, 0, text.length, textPaint, maxWrapWidth)
                .setAlignment(alignment)
                .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
                .setIncludePad(false)
                .setLineSpacing(0f, 1.02f)
                .build()

            if (layout.height <= maxAllowedHeight || size <= minSize) break
            size -= 0.75f
        }

        canvas.save()
        val dy = box.top + (box.height() - layout.height) / 2f
        canvas.translate(box.left.toFloat().coerceAtLeast(2f), dy.coerceAtLeast(0f))
        layout.draw(canvas)
        canvas.restore()
    }

    private fun sampleBlockBackground(bitmap: Bitmap, box: Rect): BackgroundSample {
        val w = bitmap.width
        val h = bitmap.height
        val step = max(1, min(box.width(), box.height()) / 14)
        val offset = 4

        val topPixels = mutableListOf<Int>()
        val bottomPixels = mutableListOf<Int>()
        val allPixels = mutableListOf<Int>()

        fun sample(x: Int, y: Int, target: MutableList<Int>) {
            val px = x.coerceIn(0, w - 1)
            val py = y.coerceIn(0, h - 1)
            val c = bitmap.getPixel(px, py)
            target.add(c)
            allPixels.add(c)
        }

        for (x in box.left..box.right step step) {
            sample(x, box.top - offset, topPixels)
            sample(x, box.bottom + offset, bottomPixels)
        }
        for (y in box.top..box.bottom step step) {
            sample(box.left - offset, y, allPixels)
            sample(box.right + offset, y, allPixels)
        }

        val midColor = medianColor(allPixels)
        val topColor = if (topPixels.isNotEmpty()) medianColor(topPixels) else midColor
        val bottomColor = if (bottomPixels.isNotEmpty()) medianColor(bottomPixels) else midColor

        val stdDev = colorStdDev(allPixels, midColor)
        return BackgroundSample(
            topColor = topColor,
            bottomColor = bottomColor,
            midColor = midColor,
            isNoisyPhoto = stdDev >= 28.0
        )
    }

    private fun sampleTextStyle(
        bitmap: Bitmap,
        block: TranslatedBlock,
        bgColor: Int
    ): Pair<Int, Boolean> {
        val bgR = Color.red(bgColor)
        val bgG = Color.green(bgColor)
        val bgB = Color.blue(bgColor)
        val contrastPixels = mutableListOf<Pair<Double, Int>>()
        var sampledCount = 0

        for (lineBox in block.lineBoxes.take(4)) {
            if (lineBox.width() <= 0 || lineBox.height() <= 0) continue
            val step = max(1, min(lineBox.width(), lineBox.height()) / 12)
            for (y in lineBox.top.coerceAtLeast(0) until lineBox.bottom.coerceAtMost(bitmap.height) step step) {
                for (x in lineBox.left.coerceAtLeast(0) until lineBox.right.coerceAtMost(bitmap.width) step step) {
                    val c = bitmap.getPixel(x, y)
                    sampledCount++
                    val dr = Color.red(c) - bgR
                    val dg = Color.green(c) - bgG
                    val db = Color.blue(c) - bgB
                    val dist = sqrt((dr * dr + dg * dg + db * db).toDouble())
                    if (dist > 48.0) {
                        contrastPixels.add(dist to c)
                    }
                }
            }
        }

        val isBold = sampledCount > 0 && (contrastPixels.size.toFloat() / sampledCount.toFloat()) > 0.36f
        val bgLum = luminance(bgColor)

        if (contrastPixels.isNotEmpty()) {
            val strongest = contrastPixels
                .sortedByDescending { it.first }
                .take(max(1, contrastPixels.size / 4))
            val r = strongest.map { Color.red(it.second) }.average().toInt()
            val g = strongest.map { Color.green(it.second) }.average().toInt()
            val b = strongest.map { Color.blue(it.second) }.average().toInt()
            val candidate = Color.rgb(r, g, b)
            if (abs(luminance(candidate) - bgLum) >= 75.0) {
                return candidate to isBold
            }
        }

        val fallbackColor = if (bgLum < 135.0) Color.WHITE else Color.rgb(20, 20, 20)
        return fallbackColor to isBold
    }

    private fun medianColor(colors: List<Int>): Int {
        if (colors.isEmpty()) return Color.WHITE
        val rs = colors.map { Color.red(it) }.sorted()
        val gs = colors.map { Color.green(it) }.sorted()
        val bs = colors.map { Color.blue(it) }.sorted()
        val mid = rs.size / 2
        return Color.rgb(rs[mid], gs[mid], bs[mid])
    }

    private fun colorStdDev(colors: List<Int>, refColor: Int): Double {
        if (colors.size < 2) return 0.0
        val rr = Color.red(refColor)
        val rg = Color.green(refColor)
        val rb = Color.blue(refColor)
        val meanSq = colors.map { c ->
            val dr = Color.red(c) - rr
            val dg = Color.green(c) - rg
            val db = Color.blue(c) - rb
            (dr * dr + dg * dg + db * db).toDouble()
        }.average()
        return sqrt(meanSq)
    }

    private fun luminance(color: Int): Double =
        0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)

    fun saveToGallery(context: Context, bitmap: Bitmap): Uri {
        val filename = "translated_${System.currentTimeMillis()}.png"
        val resolver = context.contentResolver

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, filename)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Translated")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: error(context.getString(R.string.err_create_file))

            try {
                resolver.openOutputStream(uri)?.use { stream ->
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) {
                        error(context.getString(R.string.err_write_file))
                    }
                } ?: error(context.getString(R.string.err_write_file))

                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                return uri
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                "Translated"
            )
            if (!dir.exists()) dir.mkdirs()
            val outFile = File(dir, filename)
            FileOutputStream(outFile).use { stream ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) {
                    error(context.getString(R.string.err_write_file))
                }
            }
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, filename)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                @Suppress("DEPRECATION")
                put(MediaStore.Images.Media.DATA, outFile.absolutePath)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: error(context.getString(R.string.err_create_file))
            MediaScannerConnection.scanFile(
                context,
                arrayOf(outFile.absolutePath),
                arrayOf("image/png"),
                null
            )
            return uri
        }
    }
}
