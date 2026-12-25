package com.aurallis.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class AppStringsTest {

    @Test
    fun resolveIsEnglishRespectsExplicitAndSystemLocales() {
        assertFalse(AppLocale.resolveIsEnglish(AppLanguage.JAPANESE, Locale.US))
        assertTrue(AppLocale.resolveIsEnglish(AppLanguage.ENGLISH, Locale.JAPAN))
        assertFalse(AppLocale.resolveIsEnglish(AppLanguage.SYSTEM, Locale.JAPAN))
        assertTrue(AppLocale.resolveIsEnglish(AppLanguage.SYSTEM, Locale.US))
        assertTrue(AppLocale.resolveIsEnglish(AppLanguage.SYSTEM, Locale.GERMANY))
    }

    @Test
    fun applyUpdatesTrAndBackgroundHelperImmediately() {
        AppLocale.apply(AppLanguage.ENGLISH)
        assertTrue(AppLocale.isEnglish)
        assertEquals("Settings", tr("設定", "Settings"))
        assertEquals("Language", trBg("言語", "Language"))

        AppLocale.apply(AppLanguage.JAPANESE)
        assertFalse(AppLocale.isEnglish)
        assertEquals("設定", tr("設定", "Settings"))
        assertEquals("言語", trBg("言語", "Language"))
    }
}
