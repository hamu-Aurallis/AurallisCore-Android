package com.aurallis.core

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.Locale

/**
 * Lightweight, zero-restart reactive localization engine for Aurallis Core.
 *
 * Updating [apply] flips a Compose [mutableStateOf] snapshot immediately so all UI screens
 * recompose into Japanese or English in 0 ms without restarting the Activity or interrupting
 * live DSD / USB DAC playback.
 */
object AppLocale {
    @Volatile
    private var englishVolatile: Boolean = resolveIsEnglish(AppLanguage.SYSTEM)

    var isEnglish: Boolean by mutableStateOf(englishVolatile)
        private set

    var currentLanguage: AppLanguage by mutableStateOf(AppLanguage.SYSTEM)
        private set

    fun resolveIsEnglish(
        language: AppLanguage,
        systemLocale: Locale = Locale.getDefault()
    ): Boolean = when (language) {
        AppLanguage.JAPANESE -> false
        AppLanguage.ENGLISH -> true
        AppLanguage.SYSTEM -> !systemLocale.language.equals("ja", ignoreCase = true)
    }

    fun apply(language: AppLanguage) {
        currentLanguage = language
        val en = resolveIsEnglish(language)
        englishVolatile = en
        isEnglish = en
    }

    /** Thread-safe check usable from background playback/decoder threads. */
    fun isEnglishNonCompose(): Boolean = englishVolatile
}

/**
 * Compose-reactive bilingual helper.
 * Reads [AppLocale.isEnglish] so any Composable using `tr(...)` recomposes instantly
 * when the user switches language in Settings.
 */
fun tr(ja: String, en: String): String = if (AppLocale.isEnglish) en else ja

/** Non-Compose thread-safe bilingual helper (for background services, errors, and logs). */
fun trBg(ja: String, en: String): String = if (AppLocale.isEnglishNonCompose()) en else ja
