package com.screenshottranslator.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class TranslatedBlock(
    val boundingBox: Rect,
    val lineBoxes: List<Rect>,
    val medianLineHeight: Int,
    val isCentered: Boolean,
    val originalText: String,
    val translatedText: String,
    val sourceLang: String
)

data class ProcessResult(
    val originalBitmap: Bitmap,
    val blocks: List<TranslatedBlock>,
    val detectedSources: List<String>,
    val targetLang: String,
    val failedCount: Int,
    val totalReadableBlocks: Int,
    val alreadyTargetCount: Int,
    val ocrWarningOffline: Boolean = false
)

private data class RawOcrLine(
    val box: Rect,
    val text: String,
    val scriptHint: String,
    val priority: Int,
    val blockGroupId: String,
    val confidence: Float = 85f,
    val fromTesseract: Boolean = false
)

private data class OcrBlock(
    val lines: List<RawOcrLine>,
    val box: Rect,
    val text: String,
    val scriptFamily: String,
    val medianLineHeight: Int,
    val isCentered: Boolean
)

class OcrAndTranslator(private val context: Context) {

    companion object {
        private const val CACHE_IMAGE_NAME = "active_input_photo.bin"
        private const val MAX_CACHE_BYTES = 60L * 1024L * 1024L
        private const val MAX_IMAGE_PIXELS = 6_000_000.0
        private const val MAX_IMAGE_SIDE = 4096
        private const val MAX_SCROLL_WIDTH = 1280
        private const val MAX_TESS_SIDE = 1800

        // Kirilicos raides, vizualiai panacios i lotyniskas (homoglifai)
        private const val CYRILLIC_HOMOGLYPHS = "АВЕКМНОРСТХЁІаеорсхуі"
        private const val EUROPEAN_DIACRITICS = "ąčęėįšųūžĄČĘĖĮŠŲŪŽäöüßÄÖÜñÑéèêëáàâãíìîïóòôõúùûçÇćńśźżłĆŃŚŹŻŁőűŐŰřěůďťňŘĚŮĎŤŇ"
    }

    private val latinRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val japaneseRecognizer = TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
    private val chineseRecognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    private val koreanRecognizer = TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
    private val devanagariRecognizer = TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())

    private val tesseractEngine = TesseractOcrEngine(context)

    private val languageId = LanguageIdentification.getClient(
        LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.40f).build()
    )

    private val cacheMutex = Mutex()
    private val translatorMutex = Mutex()
    private val translatorCache = mutableMapOf<String, Translator>()

    private suspend fun reportStatus(onStatus: (String) -> Unit, message: String) {
        withContext(Dispatchers.Main) {
            onStatus(message)
        }
    }

    private fun langName(code: String): String {
        val deviceLocale = Locale.getDefault()
        val normalized = LanguagePrefs.normalizeLanguageTag(code) ?: code
        return Locale.forLanguageTag(normalized)
            .getDisplayLanguage(deviceLocale)
            .ifBlank { normalized }
            .replaceFirstChar { if (it.isLowerCase()) it.titlecase(deviceLocale) else it.toString() }
    }

    suspend fun cacheUri(uri: Uri): File = withContext(Dispatchers.IO) {
        cacheMutex.withLock {
            var lastError: Exception? = null

            if (uri.scheme.equals("file", ignoreCase = true) && !uri.path.isNullOrBlank()) {
                try {
                    val srcFile = File(uri.path!!)
                    if (srcFile.exists() && srcFile.canRead()) {
                        return@withLock copyStreamToCache(FileInputStream(srcFile))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                }
            }

            val resolver = context.contentResolver

            try {
                val stream = resolver.openInputStream(uri)
                if (stream != null) {
                    return@withLock copyStreamToCache(stream)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (lastError == null) lastError = e
            }

            try {
                resolver.openTypedAssetFileDescriptor(uri, "image/*", null)?.use { afd ->
                    return@withLock copyStreamToCache(afd.createInputStream())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (lastError == null) lastError = e
            }

            try {
                resolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    return@withLock copyStreamToCache(FileInputStream(pfd.fileDescriptor))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (lastError == null) lastError = e
            }

            val reason = lastError?.localizedMessage?.takeIf { it.isNotBlank() }
                ?: lastError?.javaClass?.simpleName
                ?: context.getString(R.string.err_unsupported_format)
            error(context.getString(R.string.err_open_image_detail, reason))
        }
    }

    private fun copyStreamToCache(input: java.io.InputStream): File {
        val targetFile = File(context.cacheDir, CACHE_IMAGE_NAME)
        val tempFile = File(context.cacheDir, "$CACHE_IMAGE_NAME.tmp")
        var total = 0L

        try {
            input.use { src ->
                FileOutputStream(tempFile).use { dst ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = src.read(buffer)
                        if (read <= 0) break
                        total += read
                        if (total > MAX_CACHE_BYTES) {
                            error(context.getString(R.string.err_image_too_large))
                        }
                        dst.write(buffer, 0, read)
                    }
                    dst.flush()
                }
            }
            if (total == 0L) {
                tempFile.delete()
                error(context.getString(R.string.err_unsupported_format))
            }
            if (targetFile.exists()) targetFile.delete()
            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }
            return targetFile
        } catch (e: Exception) {
            tempFile.delete()
            throw e
        }
    }

    suspend fun processFile(
        imageFile: File,
        sourceCode: String,
        targetCode: String,
        extraRotationDegrees: Float = 0f,
        forceEnhancedOcr: Boolean = false,
        onStatus: (String) -> Unit
    ): ProcessResult = withContext(Dispatchers.Default) {
        val targetLang = LanguagePrefs.normalizeLanguageTag(targetCode)
            ?: error(context.getString(R.string.err_unsupported_target, targetCode))

        val manualSourceLang = if (sourceCode == LanguagePrefs.AUTO_CODE) {
            null
        } else {
            LanguagePrefs.normalizeLanguageTag(sourceCode)
                ?: error(context.getString(R.string.err_unsupported_source, sourceCode))
        }

        reportStatus(onStatus, context.getString(R.string.status_reading_image))
        val bitmap = loadOrientedBitmapFromFile(imageFile, extraRotationDegrees)

        if (manualSourceLang != null && manualSourceLang == targetLang) {
            return@withContext ProcessResult(
                originalBitmap = bitmap,
                blocks = emptyList(),
                detectedSources = listOf(manualSourceLang),
                targetLang = targetLang,
                failedCount = 0,
                totalReadableBlocks = 0,
                alreadyTargetCount = 0
            )
        }

        var ocrWarningOffline = false
        var mergedLines: List<RawOcrLine>

        if (manualSourceLang != null && TesseractOcrEngine.requiresTesseract(manualSourceLang)) {
            // Vartotojas tiksliai pasirinko rusu / ukrainieciu / graiku / arabu / taju ir kt. -> tiesiogiai Tesseract
            val srcName = langName(manualSourceLang)
            reportStatus(onStatus, context.getString(R.string.status_recognizing_script, srcName))

            val pass1 = runTesseractScaled(
                sourceBitmap = bitmap,
                mlkitLang = manualSourceLang,
                displayName = srcName,
                passTag = "t1",
                sparseMode = false,
                onStatus = { msg -> reportStatus(onStatus, msg) }
            )
            mergedLines = mergeTesseractLines(pass1, manualSourceLang)

            val totalChars = mergedLines.sumOf { it.text.length }
            if (forceEnhancedOcr || mergedLines.size < 2 || totalChars < 20) {
                reportStatus(onStatus, context.getString(R.string.status_recognizing_enhanced))
                val enhanced = createHighContrastGrayscale(bitmap)
                try {
                    val pass2 = runTesseractScaled(
                        sourceBitmap = enhanced,
                        mlkitLang = manualSourceLang,
                        displayName = srcName,
                        passTag = "t2",
                        sparseMode = true,
                        onStatus = { msg -> reportStatus(onStatus, msg) }
                    )
                    mergedLines = mergeTesseractLines(mergedLines + pass2, manualSourceLang)
                } finally {
                    if (enhanced !== bitmap && !enhanced.isRecycled) enhanced.recycle()
                }
            }
        } else if (manualSourceLang != null) {
            // Vartotojas tiksliai pasirinko lotynu / japonu / kinu / korejieciu / devanagari -> tiesioginis ML Kit
            reportStatus(onStatus, context.getString(R.string.status_recognizing))
            val pass1 = runSelectedMlKitRecognizer(bitmap, manualSourceLang, passTag = "p1")
            mergedLines = mergeOverlappingLines(pass1, hasReliableCyrillic = false)

            val totalChars = mergedLines.sumOf { it.text.length }
            if (forceEnhancedOcr || mergedLines.size < 3 || totalChars < 20) {
                reportStatus(onStatus, context.getString(R.string.status_recognizing_enhanced))
                val enhanced = createHighContrastGrayscale(bitmap)
                try {
                    val pass2 = runSelectedMlKitRecognizer(enhanced, manualSourceLang, passTag = "p2")
                    mergedLines = mergeOverlappingLines(mergedLines + pass2, hasReliableCyrillic = false)
                } finally {
                    if (enhanced !== bitmap && !enhanced.isRecycled) enhanced.recycle()
                }
            }
        } else {
            // AUTOMATINIS rezimas: ML Kit (lotynu/azijos/devanagari) + Tesseract kirilica (rusu/ukrainieciu/bulgaru)
            reportStatus(onStatus, context.getString(R.string.status_recognizing))
            val mlKitPass1 = runAllMlKitRecognizers(bitmap, passTag = "p1")
            var combinedCandidates = mlKitPass1.toMutableList()

            val totalMlKitChars = mlKitPass1.sumOf { it.text.length }
            if (forceEnhancedOcr || mlKitPass1.size < 3 || totalMlKitChars < 25) {
                reportStatus(onStatus, context.getString(R.string.status_recognizing_enhanced))
                val enhanced = createHighContrastGrayscale(bitmap)
                try {
                    combinedCandidates.addAll(runAllMlKitRecognizers(enhanced, passTag = "p2"))
                } finally {
                    if (enhanced !== bitmap && !enhanced.isRecycled) enhanced.recycle()
                }
            }

            // Visada patikriname kirilica (rusu kalba ir pan.), kad nepaliktu rusisku nuotrauku/atviruku neisverstu
            reportStatus(onStatus, context.getString(R.string.status_recognizing_cyrillic))
            val ruName = langName(TranslateLanguage.RUSSIAN)
            val tessRuLines = try {
                val baseRu = runTesseractScaled(
                    sourceBitmap = bitmap,
                    mlkitLang = TranslateLanguage.RUSSIAN,
                    displayName = ruName,
                    passTag = "tr1",
                    sparseMode = false,
                    onStatus = { msg -> reportStatus(onStatus, msg) }
                )
                val ruStrong = countReliableCyrillicLines(baseRu)
                if (forceEnhancedOcr || ruStrong == 0) {
                    val enhanced = createHighContrastGrayscale(bitmap)
                    try {
                        val sparseRu = runTesseractScaled(
                            sourceBitmap = enhanced,
                            mlkitLang = TranslateLanguage.RUSSIAN,
                            displayName = ruName,
                            passTag = "tr2",
                            sparseMode = true,
                            onStatus = { msg -> reportStatus(onStatus, msg) }
                        )
                        baseRu + sparseRu
                    } finally {
                        if (enhanced !== bitmap && !enhanced.isRecycled) enhanced.recycle()
                    }
                } else {
                    baseRu
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReporter.recordError(context, "OCR-TESS", e, "mode=auto lang=ru")
                ocrWarningOffline = true
                emptyList()
            }

            val hasReliableCyrillic = countReliableCyrillicLines(tessRuLines) >= 1
            if (hasReliableCyrillic) {
                combinedCandidates.addAll(tessRuLines)
            }
            mergedLines = mergeOverlappingLines(combinedCandidates, hasReliableCyrillic)
        }

        val blocks = groupLinesIntoBlocks(mergedLines)
        if (blocks.isEmpty()) {
            return@withContext ProcessResult(
                originalBitmap = bitmap,
                blocks = emptyList(),
                detectedSources = emptyList(),
                targetLang = targetLang,
                failedCount = 0,
                totalReadableBlocks = 0,
                alreadyTargetCount = 0,
                ocrWarningOffline = ocrWarningOffline
            )
        }

        val dominantLatinLang = if (manualSourceLang == null) {
            detectDominantLatinLanguage(blocks, targetLang)
        } else {
            manualSourceLang
        }

        val dominantCyrillicLang = if (manualSourceLang == null) {
            detectDominantCyrillicLanguage(blocks)
        } else {
            manualSourceLang
        }

        reportStatus(
            onStatus,
            context.getString(R.string.status_translating_blocks, blocks.size, langName(targetLang))
        )

        val translatedBlocks = mutableListOf<TranslatedBlock>()
        val usedSources = linkedSetOf<String>()
        var failedCount = 0
        var alreadyTargetCount = 0

        for (block in blocks) {
            val blockSource = if (manualSourceLang != null) {
                manualSourceLang
            } else {
                detectSourceForBlock(
                    block = block,
                    dominantLatinLang = dominantLatinLang,
                    dominantCyrillicLang = dominantCyrillicLang,
                    targetLang = targetLang
                )
            }

            if (blockSource == targetLang) {
                alreadyTargetCount++
                continue
            }

            val translator = try {
                getTranslator(blockSource, targetLang, onStatus)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReporter.recordError(context, "MODEL-DL", e, "$blockSource->$targetLang")
                failedCount++
                continue
            }

            val translatedText = try {
                translatePreservingPunctuation(translator, block.text)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReporter.recordError(context, "TRANS-BLK", e, "$blockSource->$targetLang")
                failedCount++
                continue
            }

            if (translatedText.isBlank()) {
                continue
            }

            if (translatedText.equals(block.text, ignoreCase = true)) {
                alreadyTargetCount++
                continue
            }

            usedSources.add(blockSource)
            translatedBlocks.add(
                TranslatedBlock(
                    boundingBox = clampRectToBitmap(block.box, bitmap.width, bitmap.height),
                    lineBoxes = block.lines.map { clampRectToBitmap(it.box, bitmap.width, bitmap.height) },
                    medianLineHeight = block.medianLineHeight,
                    isCentered = block.isCentered,
                    originalText = block.text,
                    translatedText = translatedText,
                    sourceLang = blockSource
                )
            )
        }

        ProcessResult(
            originalBitmap = bitmap,
            blocks = translatedBlocks,
            detectedSources = usedSources.toList(),
            targetLang = targetLang,
            failedCount = failedCount,
            totalReadableBlocks = blocks.size,
            alreadyTargetCount = alreadyTargetCount,
            ocrWarningOffline = ocrWarningOffline
        )
    }

    private suspend fun runTesseractScaled(
        sourceBitmap: Bitmap,
        mlkitLang: String,
        displayName: String,
        passTag: String,
        sparseMode: Boolean,
        onStatus: suspend (String) -> Unit
    ): List<RawOcrLine> {
        val maxSide = max(sourceBitmap.width, sourceBitmap.height)
        val scale = if (maxSide > MAX_TESS_SIDE) {
            MAX_TESS_SIDE.toFloat() / maxSide.toFloat()
        } else {
            1f
        }

        val working = if (scale < 1f) {
            val w = max(1, (sourceBitmap.width * scale).roundToInt())
            val h = max(1, (sourceBitmap.height * scale).roundToInt())
            Bitmap.createScaledBitmap(sourceBitmap, w, h, true)
        } else {
            sourceBitmap
        }
        val ownsWorking = working !== sourceBitmap

        return try {
            val invScale = 1f / scale
            val raw = tesseractEngine.recognize(
                bitmap = working,
                mlkitLangCode = mlkitLang,
                displayName = displayName,
                sparseTextMode = sparseMode,
                onStatus = onStatus
            )
            val scriptHint = if (mlkitLang in TesseractOcrEngine.CYRILLIC_LANGS) "cyrillic" else "tess_$mlkitLang"
            raw.mapIndexedNotNull { idx, item ->
                val cleaned = cleanOcrLine(item.text)
                if (!isUsefulTextLine(cleaned)) return@mapIndexedNotNull null
                if (item.confidence < 32f) return@mapIndexedNotNull null
                val mappedBox = Rect(
                    (item.box.left * invScale).roundToInt().coerceIn(0, sourceBitmap.width),
                    (item.box.top * invScale).roundToInt().coerceIn(0, sourceBitmap.height),
                    (item.box.right * invScale).roundToInt().coerceIn(0, sourceBitmap.width),
                    (item.box.bottom * invScale).roundToInt().coerceIn(0, sourceBitmap.height)
                )
                if (mappedBox.width() <= 0 || mappedBox.height() <= 0) return@mapIndexedNotNull null
                RawOcrLine(
                    box = mappedBox,
                    text = cleaned,
                    scriptHint = scriptHint,
                    priority = 4,
                    blockGroupId = "${passTag}_${scriptHint}_$idx",
                    confidence = item.confidence,
                    fromTesseract = true
                )
            }
        } finally {
            if (ownsWorking && !working.isRecycled) working.recycle()
        }
    }

    private fun countReliableCyrillicLines(lines: List<RawOcrLine>): Int {
        return lines.count { line ->
            val letters = line.text.filter { it.isLetter() }
            if (letters.length < 2) return@count false
            val cyrCount = letters.count { isCyrillic(it) }
            val nonHomo = letters.count { isNonHomoglyphCyrillic(it) }
            val ratio = cyrCount.toFloat() / letters.length.toFloat()
            ratio >= 0.65f && nonHomo >= 2 && line.confidence >= 60f
        }
    }

    private fun mergeTesseractLines(candidates: List<RawOcrLine>, mlkitLang: String): List<RawOcrLine> {
        val kept = mutableListOf<RawOcrLine>()
        val isCyr = mlkitLang in TesseractOcrEngine.CYRILLIC_LANGS
        val sorted = candidates.sortedWith(
            compareByDescending<RawOcrLine> { line ->
                val letters = line.text.filter { it.isLetter() }
                if (isCyr) {
                    val cyrCount = letters.count { isCyrillic(it) }
                    if (letters.isNotEmpty() && cyrCount.toFloat() / letters.length >= 0.5f) 1 else 0
                } else {
                    if (letters.any { it.code > 0x024F }) 1 else 0
                }
            }
                .thenByDescending { it.confidence }
                .thenByDescending { it.text.length }
        )

        for (cand in sorted) {
            val overlaps = kept.any { existing ->
                overlapRatioMin(existing.box, cand.box) > 0.45f ||
                    intersectionOverUnion(existing.box, cand.box) > 0.35f
            }
            if (!overlaps) kept.add(cand)
        }
        return kept.sortedWith(compareBy({ it.box.top }, { it.box.left }))
    }

    private fun computeTargetDimensions(width: Int, height: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return width to height
        var scale = 1.0

        val isTallScreenshot = height.toDouble() / width.toDouble() > 2.5
        if (isTallScreenshot && width > MAX_SCROLL_WIDTH) {
            scale = min(scale, MAX_SCROLL_WIDTH.toDouble() / width.toDouble())
        }

        val maxSide = max(width, height).toDouble()
        if (maxSide * scale > MAX_IMAGE_SIDE) {
            scale = min(scale, MAX_IMAGE_SIDE.toDouble() / maxSide)
        }

        val pixels = width.toDouble() * height.toDouble() * scale * scale
        if (pixels > MAX_IMAGE_PIXELS) {
            scale *= sqrt(MAX_IMAGE_PIXELS / pixels)
        }

        val tw = max(1, (width * scale).roundToInt())
        val th = max(1, (height * scale).roundToInt())
        return tw to th
    }

    private fun loadOrientedBitmapFromFile(
        imageFile: File,
        extraRotationDegrees: Float
    ): Bitmap {
        if (!imageFile.exists() || imageFile.length() == 0L) {
            error(context.getString(R.string.err_open_image))
        }

        var lastError: Exception? = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val source = ImageDecoder.createSource(imageFile)
                val decoded = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.isMutableRequired = true
                    decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
                    val (tw, th) = computeTargetDimensions(info.size.width, info.size.height)
                    if (tw != info.size.width || th != info.size.height) {
                        decoder.setTargetSize(tw, th)
                    }
                }
                val argb = ensureArgb8888(decoded)
                return applyRotation(argb, extraRotationDegrees)
            } catch (e: Exception) {
                lastError = e
            }
        }

        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(imageFile.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                error(context.getString(R.string.err_unsupported_format))
            }

            val (tw, th) = computeTargetDimensions(bounds.outWidth, bounds.outHeight)
            var sampleSize = 1
            while ((bounds.outWidth / (sampleSize * 2)) >= tw &&
                (bounds.outHeight / (sampleSize * 2)) >= th
            ) {
                sampleSize *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val raw = BitmapFactory.decodeFile(imageFile.absolutePath, decodeOpts)
                ?: error(context.getString(R.string.err_unsupported_format))

            val exifRotation = try {
                val exif = ExifInterface(imageFile.absolutePath)
                when (
                    exif.getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL
                    )
                ) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            } catch (_: Exception) {
                0f
            }

            val argb = ensureArgb8888(raw)
            return applyRotation(argb, exifRotation + extraRotationDegrees)
        } catch (e: Exception) {
            lastError = e
        }

        val reason = lastError?.localizedMessage?.takeIf { it.isNotBlank() }
            ?: lastError?.javaClass?.simpleName
            ?: context.getString(R.string.err_unsupported_format)
        error(context.getString(R.string.err_open_image_detail, reason))
    }

    private fun ensureArgb8888(bitmap: Bitmap): Bitmap {
        if (bitmap.config == Bitmap.Config.ARGB_8888) return bitmap
        val converted = bitmap.copy(Bitmap.Config.ARGB_8888, false)
        bitmap.recycle()
        return converted
    }

    private fun applyRotation(bitmap: Bitmap, degrees: Float): Bitmap {
        val normalized = ((degrees % 360f) + 360f) % 360f
        if (normalized == 0f) return bitmap
        val matrix = Matrix().apply { postRotate(normalized) }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (rotated !== bitmap) bitmap.recycle()
        return rotated
    }

    private fun clampRectToBitmap(rect: Rect, width: Int, height: Int): Rect {
        return Rect(
            rect.left.coerceIn(0, max(0, width - 1)),
            rect.top.coerceIn(0, max(0, height - 1)),
            rect.right.coerceIn(0, width),
            rect.bottom.coerceIn(0, height)
        )
    }

    private suspend fun runSelectedMlKitRecognizer(
        bitmap: Bitmap,
        mlkitLang: String,
        passTag: String
    ): List<RawOcrLine> {
        val target = when (mlkitLang) {
            TranslateLanguage.JAPANESE -> Triple(japaneseRecognizer, "ja", 3)
            TranslateLanguage.CHINESE -> Triple(chineseRecognizer, "zh", 3)
            TranslateLanguage.KOREAN -> Triple(koreanRecognizer, "ko", 3)
            TranslateLanguage.HINDI, TranslateLanguage.MARATHI -> Triple(devanagariRecognizer, "hi", 3)
            else -> Triple(latinRecognizer, "latin", 2)
        }
        return runRecognizersList(bitmap, listOf(target), passTag)
    }

    private suspend fun runAllMlKitRecognizers(bitmap: Bitmap, passTag: String): List<RawOcrLine> {
        val recognizers = listOf(
            Triple(latinRecognizer, "latin", 1),
            Triple(japaneseRecognizer, "ja", 3),
            Triple(chineseRecognizer, "zh", 2),
            Triple(koreanRecognizer, "ko", 3),
            Triple(devanagariRecognizer, "hi", 3)
        )
        return runRecognizersList(bitmap, recognizers, passTag)
    }

    private suspend fun runRecognizersList(
        bitmap: Bitmap,
        recognizers: List<Triple<com.google.mlkit.vision.text.TextRecognizer, String, Int>>,
        passTag: String
    ): List<RawOcrLine> {
        val inputImage = InputImage.fromBitmap(bitmap, 0)
        val rawLines = mutableListOf<RawOcrLine>()

        for ((recognizer, hint, priority) in recognizers) {
            val result = try {
                recognizer.process(inputImage).await()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReporter.recordError(context, "OCR-MLKIT", e, "recognizer=$hint")
                continue
            }
            for ((blockIdx, block) in result.textBlocks.withIndex()) {
                val groupId = "${passTag}_${hint}_$blockIdx"
                for (line in block.lines) {
                    val box = line.boundingBox ?: continue
                    val cleaned = cleanOcrLine(line.text)
                    if (!isUsefulTextLine(cleaned)) continue
                    rawLines.add(
                        RawOcrLine(
                            box = clampRectToBitmap(box, bitmap.width, bitmap.height),
                            text = cleaned,
                            scriptHint = hint,
                            priority = priority,
                            blockGroupId = groupId,
                            confidence = 82f,
                            fromTesseract = false
                        )
                    )
                }
            }
        }
        return rawLines
    }

    private fun cleanOcrLine(raw: String): String {
        var text = raw.replace('\u00A0', ' ').trim()
        text = text.replace(Regex("""^[•▪▸›►●○◆◇□■|¦\\/]+\s*"""), "")
        text = text.replace(Regex("""\s*[•▪▸›►●○◆◇□■|¦\\/]+$"""), "")
        text = text.replace(Regex("""\s{2,}"""), " ").trim()
        return text
    }

    private fun isUsefulTextLine(text: String): Boolean {
        if (text.isEmpty()) return false
        val letters = text.filter { it.isLetter() }
        if (letters.isEmpty()) return false
        if (letters.length == 1 && !hasNonLatinScript(letters)) return false
        val noise = text.count { !it.isLetterOrDigit() && !it.isWhitespace() && it !in ".,!?:;\'\"-()&/%+@" }
        if (noise > letters.length && letters.length <= 3) return false
        return true
    }

    private fun mergeOverlappingLines(
        candidates: List<RawOcrLine>,
        hasReliableCyrillic: Boolean
    ): List<RawOcrLine> {
        val kept = mutableListOf<RawOcrLine>()
        val sorted = candidates.sortedWith(
            compareByDescending<RawOcrLine> { scriptMatchScore(it, hasReliableCyrillic) }
                .thenByDescending { it.priority }
                .thenByDescending { it.confidence }
                .thenByDescending { it.text.length }
        )

        for (cand in sorted) {
            // Jei yra patikima kirilica, atmetame silpnas Tesseract "kirilicos" eiles, kurios atrodo kaip triuksmas
            if (cand.scriptHint == "cyrillic") {
                val letters = cand.text.filter { it.isLetter() }
                val cyrCount = letters.count { isCyrillic(it) }
                val nonHomo = letters.count { isNonHomoglyphCyrillic(it) }
                val ratio = if (letters.isNotEmpty()) cyrCount.toFloat() / letters.length else 0f
                val ok = if (nonHomo >= 2) {
                    cand.confidence >= 50f && ratio >= 0.55f
                } else {
                    hasReliableCyrillic && cand.confidence >= 58f && ratio >= 0.70f
                }
                if (!ok) continue
            }

            val existingIdx = kept.indexOfFirst { existing ->
                overlapRatioMin(existing.box, cand.box) > 0.42f ||
                    intersectionOverUnion(existing.box, cand.box) > 0.35f
            }

            if (existingIdx == -1) {
                kept.add(cand)
            } else {
                val existing = kept[existingIdx]
                if (shouldReplaceWithCyrillic(existing, cand, hasReliableCyrillic)) {
                    kept[existingIdx] = cand
                }
            }
        }
        return kept.sortedWith(compareBy({ it.box.top }, { it.box.left }))
    }

    private fun shouldReplaceWithCyrillic(
        existing: RawOcrLine,
        candidate: RawOcrLine,
        hasReliableCyrillic: Boolean
    ): Boolean {
        if (existing.scriptHint != "latin" || candidate.scriptHint != "cyrillic") return false
        // Jei ML Kit aiskiai perskaite lietuviskas/europietiskas raides su diakritikais, paliekame jas
        if (existing.text.any { it in EUROPEAN_DIACRITICS } && candidate.confidence < 85f) return false

        val letters = candidate.text.filter { it.isLetter() }
        val nonHomo = letters.count { isNonHomoglyphCyrillic(it) }
        val cyrRatio = if (letters.isNotEmpty()) letters.count { isCyrillic(it) }.toFloat() / letters.length else 0f
        val garbledLatin = looksLikeGarbledLatinFromCyrillic(existing.text)

        return when {
            garbledLatin && cyrRatio >= 0.55f && candidate.confidence >= 48f -> true
            nonHomo >= 2 && cyrRatio >= 0.65f && candidate.confidence >= 62f -> true
            hasReliableCyrillic && cyrRatio >= 0.75f && candidate.confidence >= 68f -> true
            else -> false
        }
    }

    private fun looksLikeGarbledLatinFromCyrillic(text: String): Boolean {
        val words = text.split(" ").filter { it.length >= 3 }
        if (words.isEmpty()) return false
        val weirdMixed = words.count { w ->
            val letters = w.filter { it.isLetter() }
            if (letters.length < 3) false
            else {
                val hasLower = letters.any { it.isLowerCase() }
                val hasUpperAfterFirst = letters.drop(1).any { it.isUpperCase() }
                val hasDigitInside = w.any { it.isDigit() } && letters.length >= 2
                (hasLower && hasUpperAfterFirst) || hasDigitInside
            }
        }
        return weirdMixed >= 1
    }

    private fun scriptMatchScore(line: RawOcrLine, hasReliableCyrillic: Boolean): Int {
        val text = line.text
        val hint = line.scriptHint
        val letters = text.filter { it.isLetter() }
        if (letters.isEmpty()) return 0
        val total = letters.length.toFloat()

        val kanaCount = letters.count { isKana(it) }
        val cjkCount = letters.count { isCjk(it) }
        val hangulCount = letters.count { isHangul(it) }
        val devaCount = letters.count { isDevanagari(it) }
        val cyrCount = letters.count { isCyrillic(it) }
        val nonHomoCyr = letters.count { isNonHomoglyphCyrillic(it) }
        val latinCount = letters.count { isBasicOrExtendedLatin(it) }

        return when (hint) {
            "cyrillic" -> {
                if (nonHomoCyr >= 2 && cyrCount / total >= 0.65f && line.confidence >= 62f) 105
                else if (hasReliableCyrillic && cyrCount / total >= 0.70f && line.confidence >= 65f) 96
                else 35
            }
            "ja" -> {
                if (kanaCount >= 1 && (kanaCount + cjkCount) / total >= 0.25f) 102
                else if (cjkCount >= 2 && cjkCount / total >= 0.6f) 78
                else 10
            }
            "zh" -> {
                if (kanaCount == 0 && cjkCount >= 2 && cjkCount / total >= 0.55f) 92
                else if (kanaCount == 0 && cjkCount >= 1 && cjkCount / total >= 0.8f) 82
                else 5
            }
            "ko" -> {
                if (hangulCount >= 1 && hangulCount / total >= 0.30f) 102 else 5
            }
            "hi" -> {
                if (devaCount >= 1 && devaCount / total >= 0.30f) 102 else 5
            }
            "latin" -> {
                val garbled = looksLikeGarbledLatinFromCyrillic(text)
                if (garbled) 45
                else if (latinCount >= 2 && latinCount / total >= 0.60f) 88
                else if (latinCount >= 1 && !hasNonLatinScript(letters)) 65
                else 20
            }
            else -> 80
        }
    }

    private fun groupLinesIntoBlocks(lines: List<RawOcrLine>): List<OcrBlock> {
        if (lines.isEmpty()) return emptyList()
        val ordered = lines.sortedWith(compareBy({ it.box.top }, { it.box.left }))
        val groups = mutableListOf<MutableList<RawOcrLine>>()

        for (line in ordered) {
            val lineScript = detectScriptFamily(line.text)
            var bestGroup: MutableList<RawOcrLine>? = null
            var bestGap = Int.MAX_VALUE

            for (group in groups) {
                val last = group.last()
                val groupScript = detectScriptFamily(group.joinToString(" ") { it.text })
                if (!scriptsCompatible(groupScript, lineScript)) continue

                val sameNativeGroup = last.blockGroupId == line.blockGroupId
                val h1 = last.box.height().coerceAtLeast(1)
                val h2 = line.box.height().coerceAtLeast(1)
                val avgH = (h1 + h2) / 2f
                val heightRatio = max(h1, h2).toFloat() / min(h1, h2).toFloat()
                if (heightRatio > 1.48f) continue

                val verticalGap = line.box.top - last.box.bottom
                val maxGap = if (sameNativeGroup) avgH * 1.15f else avgH * 0.90f
                if (verticalGap < -avgH * 0.45f || verticalGap > maxGap) continue

                val horizOverlap = min(last.box.right, line.box.right) - max(last.box.left, line.box.left)
                val minWidth = min(last.box.width(), line.box.width()).coerceAtLeast(1)
                val overlapFrac = horizOverlap.toFloat() / minWidth.toFloat()

                val leftDiff = abs(last.box.left - line.box.left)
                val centerDiff = abs(last.box.centerX() - line.box.centerX())

                val alignedHorizontally = overlapFrac >= 0.25f ||
                    leftDiff <= avgH * 1.8f ||
                    centerDiff <= avgH * 2.2f

                if (!alignedHorizontally) continue

                val gapScore = abs(verticalGap)
                if (gapScore < bestGap) {
                    bestGap = gapScore
                    bestGroup = group
                }
            }

            if (bestGroup != null) {
                bestGroup.add(line)
            } else {
                groups.add(mutableListOf(line))
            }
        }

        return groups.map { group ->
            val sortedLines = group.sortedWith(compareBy({ it.box.top }, { it.box.left }))
            val union = Rect(sortedLines[0].box)
            sortedLines.drop(1).forEach { union.union(it.box) }

            val heights = sortedLines.map { it.box.height() }.sorted()
            val medianH = heights[heights.size / 2].coerceAtLeast(10)

            val centered = if (sortedLines.size >= 2) {
                val leftSpread = sortedLines.maxOf { it.box.left } - sortedLines.minOf { it.box.left }
                val centerSpread = sortedLines.maxOf { it.box.centerX() } - sortedLines.minOf { it.box.centerX() }
                centerSpread < medianH * 0.8f && centerSpread < leftSpread * 0.65f
            } else {
                false
            }

            val joined = joinLinesNaturally(sortedLines)
            val family = detectScriptFamily(joined)
            OcrBlock(
                lines = sortedLines,
                box = union,
                text = joined,
                scriptFamily = family,
                medianLineHeight = medianH,
                isCentered = centered
            )
        }.sortedWith(compareBy({ it.box.top }, { it.box.left }))
    }

    private fun joinLinesNaturally(lines: List<RawOcrLine>): String {
        if (lines.size == 1) return lines[0].text
        val sb = StringBuilder(lines[0].text)
        for (i in 1 until lines.size) {
            val prev = sb.toString()
            val next = lines[i].text
            if (next.isEmpty()) continue

            val prevLast = prev.lastOrNull() ?: ' '
            val nextFirst = next.first()

            val isCjkBoundary = (isKana(prevLast) || isCjk(prevLast) || prevLast in "。、！？」』）") &&
                (isKana(nextFirst) || isCjk(nextFirst) || nextFirst in "「『（")

            val isHyphenWordBreak = prevLast == '-' &&
                prev.length >= 2 &&
                prev[prev.length - 2].isLetter() &&
                nextFirst.isLowerCase()

            when {
                isHyphenWordBreak -> {
                    sb.deleteCharAt(sb.length - 1)
                    sb.append(next)
                }
                isCjkBoundary -> sb.append(next)
                else -> {
                    sb.append(' ')
                    sb.append(next)
                }
            }
        }
        return sb.toString().trim()
    }

    private suspend fun detectDominantCyrillicLanguage(blocks: List<OcrBlock>): String {
        val sample = blocks
            .filter { it.scriptFamily == "cyrillic" }
            .joinToString(" ") { it.text }
            .take(800)

        if (sample.length < 4) return TranslateLanguage.RUSSIAN

        val candidates = try {
            languageId.identifyPossibleLanguages(sample).await()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }

        val bestCyr = candidates
            .filter { it.languageTag != "und" }
            .mapNotNull { cand ->
                val mapped = LanguagePrefs.normalizeLanguageTag(cand.languageTag) ?: return@mapNotNull null
                if (mapped in TesseractOcrEngine.CYRILLIC_LANGS) mapped to cand.confidence else null
            }
            .firstOrNull()

        return if (bestCyr != null && bestCyr.second >= 0.45f) {
            bestCyr.first
        } else {
            TranslateLanguage.RUSSIAN
        }
    }

    private suspend fun detectDominantLatinLanguage(blocks: List<OcrBlock>, targetLang: String): String {
        val latinText = blocks
            .filter { it.scriptFamily == "latin" }
            .joinToString(" ") { it.text }
            .take(800)

        if (latinText.length < 4) return TranslateLanguage.ENGLISH

        val candidates = try {
            languageId.identifyPossibleLanguages(latinText).await()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }

        val bestForeign = candidates
            .filter { it.languageTag != "und" }
            .mapNotNull { cand ->
                val mapped = LanguagePrefs.normalizeLanguageTag(cand.languageTag) ?: return@mapNotNull null
                mapped to cand.confidence
            }

        val top = bestForeign.firstOrNull()
        if (top != null && top.second >= 0.45f) {
            return top.first
        }
        return if (targetLang == TranslateLanguage.ENGLISH) {
            bestForeign.firstOrNull { it.first != targetLang }?.first ?: TranslateLanguage.ENGLISH
        } else {
            TranslateLanguage.ENGLISH
        }
    }

    private suspend fun detectSourceForBlock(
        block: OcrBlock,
        dominantLatinLang: String,
        dominantCyrillicLang: String,
        targetLang: String
    ): String {
        val text = block.text
        val letters = text.filter { it.isLetter() }
        if (letters.isEmpty()) return dominantLatinLang

        val total = letters.length.toFloat()
        when (block.scriptFamily) {
            "ja" -> return TranslateLanguage.JAPANESE
            "ko" -> return TranslateLanguage.KOREAN
            "zh" -> return TranslateLanguage.CHINESE
            "hi" -> return TranslateLanguage.HINDI
            "greek" -> return TranslateLanguage.GREEK
            "hebrew" -> return TranslateLanguage.HEBREW
            "thai" -> return TranslateLanguage.THAI
            "georgian" -> return TranslateLanguage.GEORGIAN
            "bengali" -> return TranslateLanguage.BENGALI
            "tamil" -> return TranslateLanguage.TAMIL
            "telugu" -> return TranslateLanguage.TELUGU
            "gujarati" -> return TranslateLanguage.GUJARATI
            "kannada" -> return TranslateLanguage.KANNADA
            "cyrillic" -> {
                val detected = try {
                    languageId.identifyPossibleLanguages(text).await()
                        .firstOrNull { cand ->
                            val m = LanguagePrefs.normalizeLanguageTag(cand.languageTag)
                            m != null && m in TesseractOcrEngine.CYRILLIC_LANGS && cand.confidence >= 0.60f
                        }
                        ?.let { LanguagePrefs.normalizeLanguageTag(it.languageTag) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                return detected ?: dominantCyrillicLang
            }
            "arabic" -> {
                val detected = try {
                    languageId.identifyPossibleLanguages(text).await()
                        .firstOrNull { cand ->
                            val m = LanguagePrefs.normalizeLanguageTag(cand.languageTag)
                            m != null && m in setOf("ar", "fa", "ur") && cand.confidence >= 0.55f
                        }
                        ?.let { LanguagePrefs.normalizeLanguageTag(it.languageTag) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                return detected ?: TranslateLanguage.ARABIC
            }
        }

        // Atsargine kirilicos patikra misriems blokams
        val cyrRatio = letters.count { isCyrillic(it) }.toFloat() / total
        if (cyrRatio >= 0.30f) return dominantCyrillicLang

        val candidates = try {
            languageId.identifyPossibleLanguages(text).await()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return dominantLatinLang
        }

        val top = candidates
            .firstOrNull { it.languageTag != "und" }
            ?.let { cand ->
                val mapped = LanguagePrefs.normalizeLanguageTag(cand.languageTag) ?: return@let null
                mapped to cand.confidence
            }

        if (top != null) {
            val (lang, conf) = top
            if (lang == targetLang) {
                return if (conf >= 0.80f) targetLang else dominantLatinLang
            }
            val minConfidence = if (text.length >= 25) 0.40f else 0.58f
            if (conf >= minConfidence) return lang
        }

        return dominantLatinLang
    }

    private suspend fun translatePreservingPunctuation(translator: Translator, text: String): String {
        val result = translator.translate(text).await().trim()
        return result.replace(Regex("""\s{2,}"""), " ")
    }

    private suspend fun getTranslator(
        source: String,
        target: String,
        onStatus: (String) -> Unit
    ): Translator = translatorMutex.withLock {
        val key = "${source}_$target"
        translatorCache[key]?.let { return it }

        val options = TranslatorOptions.Builder()
            .setSourceLanguage(source)
            .setTargetLanguage(target)
            .build()
        val translator = Translation.getClient(options)

        reportStatus(
            onStatus,
            context.getString(R.string.status_downloading_model, langName(source), langName(target))
        )

        try {
            translator.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
        } catch (e: CancellationException) {
            translator.close()
            throw e
        } catch (_: Exception) {
            translator.close()
            error(context.getString(R.string.err_model_download, langName(source), langName(target)))
        }

        translatorCache[key] = translator
        translator
    }

    private fun detectScriptFamily(text: String): String {
        val letters = text.filter { it.isLetter() }
        if (letters.isEmpty()) return "latin"
        val total = letters.length.toFloat()
        return when {
            letters.count { isKana(it) } >= 1 -> "ja"
            letters.count { isHangul(it) } / total >= 0.25f -> "ko"
            letters.count { isCjk(it) } / total >= 0.25f -> "zh"
            letters.count { isCyrillic(it) } / total >= 0.30f -> "cyrillic"
            letters.count { isGreek(it) } / total >= 0.30f -> "greek"
            letters.count { isArabic(it) } / total >= 0.30f -> "arabic"
            letters.count { isHebrew(it) } / total >= 0.30f -> "hebrew"
            letters.count { isThai(it) } / total >= 0.30f -> "thai"
            letters.count { isGeorgian(it) } / total >= 0.30f -> "georgian"
            letters.count { isDevanagari(it) } / total >= 0.25f -> "hi"
            letters.count { isBengali(it) } / total >= 0.25f -> "bengali"
            letters.count { isTamil(it) } / total >= 0.25f -> "tamil"
            letters.count { isTelugu(it) } / total >= 0.25f -> "telugu"
            letters.count { isGujarati(it) } / total >= 0.25f -> "gujarati"
            letters.count { isKannada(it) } / total >= 0.25f -> "kannada"
            else -> "latin"
        }
    }

    private fun scriptsCompatible(a: String, b: String): Boolean = a == b

    private fun hasNonLatinScript(s: String): Boolean = s.any {
        isKana(it) || isCjk(it) || isHangul(it) || isDevanagari(it) ||
            isCyrillic(it) || isGreek(it) || isArabic(it) || isHebrew(it) ||
            isThai(it) || isGeorgian(it) || isBengali(it) ||
            isTamil(it) || isTelugu(it) || isGujarati(it) || isKannada(it)
    }

    private fun isKana(c: Char) = c.code in 0x3040..0x30FF
    private fun isCjk(c: Char) = c.code in 0x4E00..0x9FFF || c.code in 0x3400..0x4DBF
    private fun isHangul(c: Char) = c.code in 0xAC00..0xD7AF || c.code in 0x1100..0x11FF
    private fun isCyrillic(c: Char) = c.code in 0x0400..0x04FF || c.code in 0x0500..0x052F
    private fun isNonHomoglyphCyrillic(c: Char) = isCyrillic(c) && c !in CYRILLIC_HOMOGLYPHS
    private fun isGreek(c: Char) = c.code in 0x0370..0x03FF || c.code in 0x1F00..0x1FFF
    private fun isArabic(c: Char) = c.code in 0x0600..0x06FF || c.code in 0x0750..0x077F
    private fun isHebrew(c: Char) = c.code in 0x0590..0x05FF
    private fun isThai(c: Char) = c.code in 0x0E00..0x0E7F
    private fun isGeorgian(c: Char) = c.code in 0x10A0..0x10FF
    private fun isDevanagari(c: Char) = c.code in 0x0900..0x097F
    private fun isBengali(c: Char) = c.code in 0x0980..0x09FF
    private fun isTamil(c: Char) = c.code in 0x0B80..0x0BFF
    private fun isTelugu(c: Char) = c.code in 0x0C00..0x0C7F
    private fun isGujarati(c: Char) = c.code in 0x0A80..0x0AFF
    private fun isKannada(c: Char) = c.code in 0x0C80..0x0CFF
    private fun isBasicOrExtendedLatin(c: Char) =
        c.code in 0x0041..0x005A || c.code in 0x0061..0x007A || c.code in 0x00C0..0x024F || c.code in 0x1E00..0x1EFF

    private fun overlapRatioMin(a: Rect, b: Rect): Float {
        val interW = max(0, min(a.right, b.right) - max(a.left, b.left))
        val interH = max(0, min(a.bottom, b.bottom) - max(a.top, b.top))
        val interArea = interW * interH
        if (interArea == 0) return 0f
        val minArea = min(a.width() * a.height(), b.width() * b.height()).coerceAtLeast(1)
        return interArea.toFloat() / minArea.toFloat()
    }

    private fun intersectionOverUnion(a: Rect, b: Rect): Float {
        val interW = max(0, min(a.right, b.right) - max(a.left, b.left))
        val interH = max(0, min(a.bottom, b.bottom) - max(a.top, b.top))
        val interArea = interW * interH
        if (interArea == 0) return 0f
        val unionArea = (a.width() * a.height() + b.width() * b.height() - interArea).coerceAtLeast(1)
        return interArea.toFloat() / unionArea.toFloat()
    }

    private fun createHighContrastGrayscale(src: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val gray = ColorMatrix().apply { setSaturation(0f) }
        val contrast = 1.45f
        val translate = (-0.5f * contrast + 0.5f) * 255f
        val boost = ColorMatrix(
            floatArrayOf(
                contrast, 0f, 0f, 0f, translate,
                0f, contrast, 0f, 0f, translate,
                0f, 0f, contrast, 0f, translate,
                0f, 0f, 0f, 1f, 0f
            )
        )
        gray.postConcat(boost)
        val paint = Paint().apply { colorFilter = ColorMatrixColorFilter(gray) }
        canvas.drawBitmap(src, 0f, 0f, paint)
        return out
    }

    fun close() {
        latinRecognizer.close()
        japaneseRecognizer.close()
        chineseRecognizer.close()
        koreanRecognizer.close()
        devanagariRecognizer.close()
        tesseractEngine.close()
        languageId.close()
        translatorCache.values.forEach { it.close() }
        translatorCache.clear()
    }
}
