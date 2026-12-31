package com.screenshottranslator.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import com.googlecode.tesseract.android.ResultIterator
import com.googlecode.tesseract.android.TessBaseAPI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class TessOcrLine(
    val box: Rect,
    val text: String,
    val confidence: Float
)

/**
 * Tesseract 4/5 OCR variklis rasmenims, kuriu nepalaiko ML Kit OCR:
 * kirilicai (rusu, ukrainieciu, baltarusiu, bulgaru, makedonu), graiku, arabu,
 * persų, urdų, hebraju, taju, gruzinu, bengalu, tamilu, telugu, gudzaratu, kanadu.
 * Modeliai pirmiausia imami is APK assets/tessdata/ (jei ideti), kitaip viena karta
 * automatiskai atsiunciami is oficialios tessdata_fast saugyklos.
 */
class TesseractOcrEngine(private val context: Context) {

    companion object {
        private const val MIN_MODEL_BYTES = 100_000L
        private const val MAX_REDIRECTS = 5

        // ML Kit Translate kalbos kodas -> Tesseract tessdata_fast failo vardas
        private val TESS_LANG_MAP = mapOf(
            "ru" to "rus",
            "uk" to "ukr",
            "be" to "bel",
            "bg" to "bul",
            "mk" to "mkd",
            "el" to "ell",
            "ar" to "ara",
            "fa" to "fas",
            "ur" to "urd",
            "he" to "heb",
            "th" to "tha",
            "ka" to "kat",
            "bn" to "ben",
            "ta" to "tam",
            "te" to "tel",
            "gu" to "guj",
            "kn" to "kan"
        )

        val CYRILLIC_LANGS = setOf("ru", "uk", "be", "bg", "mk")

        fun tessCodeFor(mlkitLang: String): String? = TESS_LANG_MAP[mlkitLang]

        fun requiresTesseract(mlkitLang: String): Boolean = TESS_LANG_MAP.containsKey(mlkitLang)
    }

    private val mutex = Mutex()
    private var api: TessBaseAPI? = null
    private var loadedTessLang: String? = null

    private val tessRootDir: File by lazy {
        File(context.filesDir, "tesseract")
    }

    private val tessDataDir: File by lazy {
        File(tessRootDir, "tessdata")
    }

    suspend fun recognize(
        bitmap: Bitmap,
        mlkitLangCode: String,
        displayName: String,
        sparseTextMode: Boolean = false,
        onStatus: suspend (String) -> Unit
    ): List<TessOcrLine> = withContext(Dispatchers.Default) {
        val tessLang = tessCodeFor(mlkitLangCode) ?: return@withContext emptyList()
        mutex.withLock {
            val engine = ensureEngineReady(tessLang, displayName, onStatus)
            val safeBitmap = if (bitmap.config == Bitmap.Config.ARGB_8888 && !bitmap.isRecycled) {
                bitmap
            } else {
                bitmap.copy(Bitmap.Config.ARGB_8888, false)
            }
            val ownsCopy = safeBitmap !== bitmap

            try {
                engine.setPageSegMode(
                    if (sparseTextMode) TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT
                    else TessBaseAPI.PageSegMode.PSM_AUTO
                )
                engine.setVariable("preserve_interword_spaces", "1")
                engine.setImage(safeBitmap)

                // Butina iskviesti getUTF8Text(), kad Tesseract uzbaigtu atpazinima ir uzpildytu ResultIterator
                engine.getUTF8Text()

                val lines = mutableListOf<TessOcrLine>()
                val iterator: ResultIterator? = engine.getResultIterator()
                if (iterator != null) {
                    try {
                        iterator.begin()
                        val level = TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE
                        do {
                            val rawText = iterator.getUTF8Text(level) ?: continue
                            val text = rawText.trim()
                            if (text.isEmpty()) continue
                            val conf = iterator.confidence(level)
                            val coords = iterator.getBoundingBox(level)
                            if (coords != null && coords.size == 4) {
                                val left = coords[0].coerceIn(0, safeBitmap.width)
                                val top = coords[1].coerceIn(0, safeBitmap.height)
                                val right = coords[2].coerceIn(0, safeBitmap.width)
                                val bottom = coords[3].coerceIn(0, safeBitmap.height)
                                if (right > left && bottom > top) {
                                    lines.add(
                                        TessOcrLine(
                                            box = Rect(left, top, right, bottom),
                                            text = text,
                                            confidence = conf
                                        )
                                    )
                                }
                            }
                        } while (iterator.next(level))
                    } finally {
                        iterator.delete()
                    }
                }
                engine.clear()
                lines
            } finally {
                if (ownsCopy && !safeBitmap.isRecycled) {
                    safeBitmap.recycle()
                }
            }
        }
    }

    private suspend fun ensureEngineReady(
        tessLang: String,
        displayName: String,
        onStatus: suspend (String) -> Unit
    ): TessBaseAPI {
        val current = api
        if (current != null && loadedTessLang == tessLang) {
            return current
        }

        ensureModelFile(tessLang, displayName, onStatus)

        recycleLocked()

        val newApi = TessBaseAPI()
        val ok = try {
            newApi.init(tessRootDir.absolutePath, tessLang)
        } catch (e: Exception) {
            try { newApi.recycle() } catch (_: Exception) {}
            File(tessDataDir, "$tessLang.traineddata").delete()
            error(context.getString(R.string.err_ocr_init, displayName))
        }

        if (!ok) {
            try { newApi.recycle() } catch (_: Exception) {}
            File(tessDataDir, "$tessLang.traineddata").delete()
            error(context.getString(R.string.err_ocr_init, displayName))
        }

        api = newApi
        loadedTessLang = tessLang
        return newApi
    }

    private suspend fun ensureModelFile(
        tessLang: String,
        displayName: String,
        onStatus: suspend (String) -> Unit
    ) = withContext(Dispatchers.IO) {
        if (!tessDataDir.exists()) tessDataDir.mkdirs()
        val modelFile = File(tessDataDir, "$tessLang.traineddata")
        if (isValidModelFile(modelFile)) return@withContext

        if (modelFile.exists()) modelFile.delete()

        // 1. Jei modelis jau pridetas APK viduje (assets/tessdata/), kopijuojame be interneto
        val assetPath = "tessdata/$tessLang.traineddata"
        val copiedFromAssets = try {
            val assetList = context.assets.list("tessdata")
            if (assetList != null && assetList.contains("$tessLang.traineddata")) {
                val tempFile = File(tessDataDir, "$tessLang.traineddata.tmp")
                context.assets.open(assetPath).use { input ->
                    FileOutputStream(tempFile).use { output ->
                        input.copyTo(output, bufferSize = 16 * 1024)
                        output.flush()
                    }
                }
                if (isValidModelFile(tempFile)) {
                    tempFile.renameTo(modelFile) || run {
                        tempFile.copyTo(modelFile, overwrite = true)
                        tempFile.delete()
                        true
                    }
                } else {
                    tempFile.delete()
                    false
                }
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }

        if (copiedFromAssets && isValidModelFile(modelFile)) return@withContext

        // 2. Atsiunciame oficialu greita tessdata_fast modeli vienam kartui
        onStatus(context.getString(R.string.status_downloading_ocr, displayName))

        val candidateUrls = listOf(
            "https://raw.githubusercontent.com/tesseract-ocr/tessdata_fast/4.1.0/$tessLang.traineddata",
            "https://raw.githubusercontent.com/tesseract-ocr/tessdata_fast/main/$tessLang.traineddata"
        )

        var lastError: Exception? = null
        for (urlStr in candidateUrls) {
            try {
                downloadToFile(urlStr, modelFile)
                if (isValidModelFile(modelFile)) {
                    return@withContext
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                modelFile.delete()
            }
        }

        val reason = lastError?.localizedMessage?.takeIf { it.isNotBlank() } ?: ""
        val base = context.getString(R.string.err_ocr_model_download, displayName)
        error(if (reason.isNotEmpty()) "$base ($reason)" else base)
    }

    private fun downloadToFile(startUrl: String, targetFile: File) {
        var currentUrl = startUrl
        var redirects = 0
        var connection: HttpURLConnection? = null

        try {
            while (true) {
                val url = URL(currentUrl)
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "PhotoTranslatorAndroid/2.0")
                }
                connection = conn
                val code = conn.responseCode

                if (code in 300..399) {
                    val location = conn.getHeaderField("Location")
                        ?: error("Empty redirect")
                    conn.disconnect()
                    connection = null
                    redirects++
                    if (redirects > MAX_REDIRECTS) error("Too many redirects")
                    currentUrl = URL(url, location).toString()
                    continue
                }

                if (code != HttpURLConnection.HTTP_OK) {
                    error("HTTP $code")
                }

                val tempFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
                try {
                    var total = 0L
                    conn.inputStream.use { input ->
                        FileOutputStream(tempFile).use { output ->
                            val buffer = ByteArray(16 * 1024)
                            while (true) {
                                val read = input.read(buffer)
                                if (read <= 0) break
                                output.write(buffer, 0, read)
                                total += read
                            }
                            output.flush()
                        }
                    }
                    if (!isValidModelFile(tempFile) || total < MIN_MODEL_BYTES) {
                        error("Downloaded OCR file is incomplete")
                    }
                    if (targetFile.exists()) targetFile.delete()
                    if (!tempFile.renameTo(targetFile)) {
                        tempFile.copyTo(targetFile, overwrite = true)
                        tempFile.delete()
                    }
                } catch (e: Exception) {
                    tempFile.delete()
                    throw e
                }
                return
            }
        } finally {
            connection?.disconnect()
        }
    }

    private fun isValidModelFile(file: File): Boolean {
        if (!file.exists() || file.length() < MIN_MODEL_BYTES) return false
        return try {
            val head = ByteArray(16)
            val count = file.inputStream().use { it.read(head) }
            if (count <= 0) return false
            val prefix = String(head, 0, count, Charsets.US_ASCII).trimStart()
            // Apsauga, kad klaidos HTML puslapis nebutu palaikytas OCR modeliu
            !prefix.startsWith("<")
        } catch (_: Exception) {
            false
        }
    }

    private fun recycleLocked() {
        val old = api
        api = null
        loadedTessLang = null
        if (old != null) {
            try {
                old.recycle()
            } catch (_: Exception) {
            }
        }
    }

    fun close() {
        recycleLocked()
    }
}
