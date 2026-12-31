package com.screenshottranslator.app

import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ErrorSummary(
    val code: String,
    val timestamp: String,
    val summary: String,
    val isCrash: Boolean
)

/**
 * Saugiai ir automatiskai issaugo paskutine programos klaida ir kritimo (crash) zurnala
 * vidineje programos atmintyje (be nuotrauku ar asmeninio teksto).
 * Suderinama su Android 7.0+ (minSdk 24).
 */
object ErrorReporter {

    private const val CRASH_FILE = "last_crash_log.txt"
    private const val ERROR_FILE = "last_error_log.txt"
    private const val MAX_STACK_EMAIL = 1100
    private const val MAX_STACK_FULL = 6000
    private const val MAX_MESSAGE_LEN = 350

    private const val KEY_CODE = "CODE="
    private const val KEY_TIME = "TIME="
    private const val KEY_TYPE = "TYPE="
    private const val KEY_MSG = "MSG="
    private const val KEY_DETAIL = "DETAIL="
    private const val KEY_STACK = "STACK="

    private val lock = Any()
    @Volatile
    private var crashHandlerInstalled = false

    fun installCrashHandler(context: Context) {
        if (crashHandlerInstalled) return
        val appContext = context.applicationContext
        synchronized(lock) {
            if (crashHandlerInstalled) return
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                try {
                    val safeThreadName = thread.name.ifBlank { "unknown" }
                    val code = writeEntry(
                        context = appContext,
                        fileName = CRASH_FILE,
                        prefix = "CRASH",
                        throwable = throwable,
                        detail = "thread=$safeThreadName",
                        maxStackLen = MAX_STACK_FULL
                    )
                    android.util.Log.e("PhotoTranslator", "Uncaught crash recorded: $code", throwable)
                } catch (_: Throwable) {
                    // Negalima sukelti naujos klaidos kritimo dorokleje
                } finally {
                    previous?.uncaughtException(thread, throwable)
                }
            }
            crashHandlerInstalled = true
        }
    }

    fun recordError(
        context: Context,
        prefix: String,
        throwable: Throwable? = null,
        detail: String? = null
    ): String {
        return try {
            writeEntry(
                context = context.applicationContext,
                fileName = ERROR_FILE,
                prefix = prefix,
                throwable = throwable,
                detail = detail,
                maxStackLen = MAX_STACK_FULL
            )
        } catch (_: Throwable) {
            generateCode(prefix, throwable)
        }
    }

    fun getLatestSummary(context: Context): ErrorSummary? {
        return synchronized(lock) {
            val crash = readEntry(context.applicationContext, CRASH_FILE)
            val err = readEntry(context.applicationContext, ERROR_FILE)
            val chosen = when {
                crash != null && err != null -> {
                    if (crash.timeMillis >= err.timeMillis) crash to true else err to false
                }
                crash != null -> crash to true
                err != null -> err to false
                else -> return null
            }
            val (entry, isCrash) = chosen
            ErrorSummary(
                code = entry.code,
                timestamp = entry.timestamp,
                summary = entry.message.ifBlank { entry.exceptionType },
                isCrash = isCrash
            )
        }
    }

    fun clearLogs(context: Context) {
        synchronized(lock) {
            try { File(context.applicationContext.filesDir, CRASH_FILE).delete() } catch (_: Throwable) {}
            try { File(context.applicationContext.filesDir, ERROR_FILE).delete() } catch (_: Throwable) {}
        }
    }

    fun buildReportBody(
        context: Context,
        appName: String,
        versionName: String,
        versionCode: Long,
        sourceLang: String,
        targetLang: String,
        enhancedOcr: Boolean,
        userNotes: String,
        forEmailIntent: Boolean
    ): String {
        val sb = StringBuilder()
        val trimmedNotes = userNotes.trim()

        if (trimmedNotes.isNotEmpty()) {
            sb.appendLine(context.getString(R.string.report_section_notes))
            sb.appendLine(trimmedNotes)
            sb.appendLine()
        } else if (forEmailIntent) {
            sb.appendLine(context.getString(R.string.report_notes_placeholder))
            sb.appendLine()
        }

        sb.appendLine("---")
        sb.appendLine("App: $appName v$versionName (build $versionCode)")
        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
        sb.appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        sb.appendLine("Locale: ${Locale.getDefault().toLanguageTag()}")
        sb.appendLine("Languages: $sourceLang -> $targetLang | OCR+: ${if (enhancedOcr) "ON" else "OFF"}")

        val stackLimit = if (forEmailIntent) MAX_STACK_EMAIL else MAX_STACK_FULL
        val (crashEntry, errorEntry) = synchronized(lock) {
            readEntry(context.applicationContext, CRASH_FILE) to
                readEntry(context.applicationContext, ERROR_FILE)
        }

        if (crashEntry == null && errorEntry == null) {
            sb.appendLine()
            sb.appendLine("Error log: none recorded")
            return sb.toString().trimEnd()
        }

        if (crashEntry != null) {
            sb.appendLine()
            appendEntry(sb, "LAST CRASH", crashEntry, stackLimit)
        }
        if (errorEntry != null) {
            sb.appendLine()
            val limit = if (forEmailIntent && crashEntry != null) 550 else stackLimit
            appendEntry(sb, "LAST ERROR", errorEntry, limit)
        }

        return sb.toString().trimEnd()
    }

    private fun appendEntry(
        sb: StringBuilder,
        label: String,
        entry: StoredEntry,
        maxStackLen: Int
    ) {
        sb.appendLine("[$label]")
        sb.appendLine("Code: ${entry.code}")
        sb.appendLine("Time: ${entry.timestamp}")
        if (entry.exceptionType.isNotBlank()) sb.appendLine("Type: ${entry.exceptionType}")
        if (entry.message.isNotBlank()) sb.appendLine("Message: ${entry.message}")
        if (entry.detail.isNotBlank()) sb.appendLine("Context: ${entry.detail}")
        if (entry.stackTrace.isNotBlank()) {
            val clipped = clipStack(entry.stackTrace, maxStackLen)
            sb.appendLine("Stack:")
            sb.appendLine(clipped)
        }
    }

    private fun clipStack(raw: String, maxLen: Int): String {
        val clean = raw.trim()
        if (clean.length <= maxLen) return clean
        return clean.take(maxLen).trimEnd() + "\n... (truncated)"
    }

    private fun writeEntry(
        context: Context,
        fileName: String,
        prefix: String,
        throwable: Throwable?,
        detail: String?,
        maxStackLen: Int
    ): String {
        val nowMs = System.currentTimeMillis()
        val code = generateCode(prefix, throwable)
        val timestamp = formatTime(nowMs)
        val exType = throwable?.javaClass?.name ?: "ManualLog"
        val rawMsg = throwable?.message?.replace('\n', ' ')?.replace('\r', ' ')?.trim().orEmpty()
        val msg = rawMsg.take(MAX_MESSAGE_LEN)
        val cleanDetail = detail?.replace('\n', ' ')?.replace('\r', ' ')?.trim()?.take(220).orEmpty()
        val stack = if (throwable != null) {
            val sw = StringWriter()
            throwable.printStackTrace(PrintWriter(sw))
            sw.toString().take(maxStackLen)
        } else {
            ""
        }

        val payload = buildString {
            append(KEY_CODE).append(code).append('\n')
            append(KEY_TIME).append(timestamp).append('|').append(nowMs).append('\n')
            append(KEY_TYPE).append(exType).append('\n')
            append(KEY_MSG).append(msg).append('\n')
            append(KEY_DETAIL).append(cleanDetail).append('\n')
            append(KEY_STACK).append('\n')
            append(stack)
        }

        synchronized(lock) {
            val target = File(context.filesDir, fileName)
            val tmp = File(context.filesDir, "$fileName.tmp")
            tmp.writeText(payload, Charsets.UTF_8)
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }
        return code
    }

    private data class StoredEntry(
        val code: String,
        val timestamp: String,
        val timeMillis: Long,
        val exceptionType: String,
        val message: String,
        val detail: String,
        val stackTrace: String
    )

    private fun readEntry(context: Context, fileName: String): StoredEntry? {
        return try {
            val file = File(context.filesDir, fileName)
            if (!file.exists() || file.length() == 0L) return null
            val content = file.readText(Charsets.UTF_8)
            val marker = "$KEY_STACK\n"
            val stackIdx = content.indexOf(marker)
            val headerPart = if (stackIdx >= 0) content.substring(0, stackIdx) else content
            val stackPart = if (stackIdx >= 0) content.substring(stackIdx + marker.length).trim() else ""

            var code = "ERR"
            var timestamp = ""
            var timeMs = file.lastModified()
            var type = ""
            var msg = ""
            var detail = ""

            for (line in headerPart.lineSequence()) {
                when {
                    line.startsWith(KEY_CODE) -> code = line.removePrefix(KEY_CODE).trim()
                    line.startsWith(KEY_TIME) -> {
                        val raw = line.removePrefix(KEY_TIME).trim()
                        val parts = raw.split('|')
                        timestamp = parts.getOrNull(0).orEmpty()
                        timeMs = parts.getOrNull(1)?.toLongOrNull() ?: file.lastModified()
                    }
                    line.startsWith(KEY_TYPE) -> type = line.removePrefix(KEY_TYPE).trim()
                    line.startsWith(KEY_MSG) -> msg = line.removePrefix(KEY_MSG).trim()
                    line.startsWith(KEY_DETAIL) -> detail = line.removePrefix(KEY_DETAIL).trim()
                }
            }

            StoredEntry(
                code = code,
                timestamp = timestamp,
                timeMillis = timeMs,
                exceptionType = type,
                message = msg,
                detail = detail,
                stackTrace = stackPart
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun generateCode(prefix: String, throwable: Throwable?): String {
        val cleanPrefix = prefix.uppercase(Locale.ROOT).filter { it.isLetterOrDigit() || it == '-' }
            .ifBlank { "ERR" }
        val seed = (throwable?.javaClass?.simpleName?.hashCode() ?: 0) xor
            (throwable?.message?.hashCode() ?: 0) xor
            (System.currentTimeMillis() and 0xFFFFL).toInt()
        val hex = String.format(Locale.ROOT, "%04X", seed and 0xFFFF)
        return "$cleanPrefix-$hex"
    }

    private fun formatTime(timeMs: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
        return fmt.format(Date(timeMs))
    }
}
