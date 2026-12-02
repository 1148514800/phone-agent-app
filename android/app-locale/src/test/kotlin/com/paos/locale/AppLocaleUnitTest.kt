package com.paos.locale

import org.junit.Assert.assertEquals
import org.junit.Test

class AppLocaleUnitTest {

    @Test
    fun `language tag normalization maps zh-CN en follow-system and falls back unsupported locales to English`() {
        assertEquals(AppLanguageOption.FOLLOW_SYSTEM, AppLanguageOption.fromLanguageTag(""))
        assertEquals(AppLanguageOption.FOLLOW_SYSTEM, AppLanguageOption.fromLanguageTag(null))
        assertEquals(AppLanguageOption.FOLLOW_SYSTEM, AppLanguageOption.fromLanguageTag("   "))

        assertEquals(AppLanguageOption.SIMPLIFIED_CHINESE, AppLanguageOption.fromLanguageTag("zh"))
        assertEquals(AppLanguageOption.SIMPLIFIED_CHINESE, AppLanguageOption.fromLanguageTag("zh-CN"))
        assertEquals(AppLanguageOption.SIMPLIFIED_CHINESE, AppLanguageOption.fromLanguageTag("zh-Hans-CN"))
        assertEquals(AppLanguageOption.SIMPLIFIED_CHINESE, AppLanguageOption.fromLanguageTag("zh_CN"))

        assertEquals(AppLanguageOption.ENGLISH, AppLanguageOption.fromLanguageTag("en"))
        assertEquals(AppLanguageOption.ENGLISH, AppLanguageOption.fromLanguageTag("en-US"))
        assertEquals(AppLanguageOption.ENGLISH, AppLanguageOption.fromLanguageTag("en-GB"))

        // Unsupported system locales fall back cleanly to English
        assertEquals(AppLanguageOption.ENGLISH, AppLanguageOption.fromLanguageTag("fr-FR"))
        assertEquals(AppLanguageOption.ENGLISH, AppLanguageOption.fromLanguageTag("ja-JP"))
        assertEquals(AppLanguageOption.ENGLISH, AppLanguageOption.fromLanguageTag("de-DE"))
    }
}
