package com.screenshottranslator.app

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.google.mlkit.nl.translate.TranslateLanguage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException
import java.text.Collator
import java.util.Locale

private val Context.dataStore by preferencesDataStore(name = "language_settings")

data class LanguageOption(
    val code: String,
    val displayName: String,
    val nativeName: String = ""
) {
    fun label(): String = if (code == LanguagePrefs.AUTO_CODE) displayName else "$displayName ($code)"
}

data class SavedLanguages(
    val sourceCode: String, // "auto" arba ML Kit kalbos kodas, pvz. "ru", "en", "ja"
    val targetCode: String  // pvz. "lt"
)

class LanguagePrefs(private val context: Context) {

    companion object {
        const val AUTO_CODE = "auto"
        private val KEY_SOURCE = stringPreferencesKey("source_lang")
        private val KEY_TARGET = stringPreferencesKey("target_lang")

        fun normalizeLanguageTag(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val cleaned = raw.trim().lowercase(Locale.ROOT).substringBefore('-').substringBefore('_')
            val alias = when (cleaned) {
                "iw" -> "he"
                "in" -> "id"
                "nb", "nn" -> "no"
                "zh" -> "zh"
                else -> cleaned
            }
            return TranslateLanguage.fromLanguageTag(alias)
                ?: TranslateLanguage.fromLanguageTag(raw.trim())
        }
    }

    fun getAllLanguages(): List<LanguageOption> {
        val deviceLocale = Locale.getDefault()
        val collator = Collator.getInstance(deviceLocale)
        return TranslateLanguage.getAllLanguages()
            .distinct()
            .map { code ->
                val langLocale = Locale.forLanguageTag(code)
                val localized = langLocale.getDisplayLanguage(deviceLocale)
                    .ifBlank { code }
                    .replaceFirstChar { if (it.isLowerCase()) it.titlecase(deviceLocale) else it.toString() }
                val native = langLocale.getDisplayLanguage(langLocale)
                    .ifBlank { "" }
                    .replaceFirstChar { if (it.isLowerCase()) it.titlecase(langLocale) else it.toString() }
                LanguageOption(code = code, displayName = localized, nativeName = native)
            }
            .sortedWith(Comparator { a, b -> collator.compare(a.displayName, b.displayName) })
    }

    fun displayNameFor(code: String): String {
        if (code == AUTO_CODE) return context.getString(R.string.option_auto)
        val deviceLocale = Locale.getDefault()
        val normalized = normalizeLanguageTag(code) ?: code
        return Locale.forLanguageTag(normalized)
            .getDisplayLanguage(deviceLocale)
            .ifBlank { normalized }
            .replaceFirstChar { if (it.isLowerCase()) it.titlecase(deviceLocale) else it.toString() }
    }

    private fun defaultTargetForRegion(): String {
        val regionLang = Locale.getDefault().language
        return normalizeLanguageTag(regionLang) ?: TranslateLanguage.ENGLISH
    }

    val savedLanguages: Flow<SavedLanguages> = context.dataStore.data
        .catch { err ->
            if (err is IOException) emit(emptyPreferences()) else throw err
        }
        .map { prefs ->
            val storedSource = prefs[KEY_SOURCE]
            val validSource = when {
                storedSource.isNullOrBlank() || storedSource == AUTO_CODE -> AUTO_CODE
                else -> normalizeLanguageTag(storedSource) ?: AUTO_CODE
            }
            val storedTarget = prefs[KEY_TARGET]
            val validTarget = normalizeLanguageTag(storedTarget) ?: defaultTargetForRegion()
            SavedLanguages(
                sourceCode = validSource,
                targetCode = validTarget
            )
        }

    suspend fun saveSource(code: String) {
        val normalized = if (code == AUTO_CODE) {
            AUTO_CODE
        } else {
            normalizeLanguageTag(code) ?: AUTO_CODE
        }
        context.dataStore.edit { it[KEY_SOURCE] = normalized }
    }

    suspend fun saveTarget(code: String) {
        val normalized = normalizeLanguageTag(code) ?: return
        context.dataStore.edit { it[KEY_TARGET] = normalized }
    }
}
