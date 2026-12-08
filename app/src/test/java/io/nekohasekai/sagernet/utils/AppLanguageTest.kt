package io.nekohasekai.sagernet.utils

import io.nekohasekai.sagernet.byedpi.ByeDpiPresets
import io.nekohasekai.sagernet.group.SubscriptionFailureCategory
import io.nekohasekai.sagernet.ui.tv.TvOverlayFailureText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class AppLanguageTest {
    @Test
    fun normalizeTagMapsSupportedAndEmpty() {
        assertEquals("", AppLanguage.normalizeTag(null))
        assertEquals("", AppLanguage.normalizeTag(""))
        assertEquals("", AppLanguage.normalizeTag("system"))
        assertEquals("en", AppLanguage.normalizeTag("en-US"))
        assertEquals("ru", AppLanguage.normalizeTag("ru_RU"))
        assertEquals("zh-CN", AppLanguage.normalizeTag("zh"))
        assertEquals("zh-CN", AppLanguage.normalizeTag("zh_CN"))
        assertEquals("zh-CN", AppLanguage.normalizeTag("zh-Hans-CN"))
    }

    @Test
    fun resolveLocaleReturnsExpectedLocales() {
        assertNull(AppLanguage.resolveLocale(""))
        assertEquals(Locale.ENGLISH, AppLanguage.resolveLocale("en"))
        assertEquals("ru", AppLanguage.resolveLocale("ru")?.language)
        assertEquals(Locale.SIMPLIFIED_CHINESE, AppLanguage.resolveLocale("zh-CN"))
    }

    @Test
    fun readmeAssetMatchesLocaleLanguage() {
        assertEquals("README.md", AppLanguage.readmeAssetForLocale(null))
        assertEquals("README.md", AppLanguage.readmeAssetForLocale(Locale.ENGLISH))
        assertEquals("README.ru.md", AppLanguage.readmeAssetForLocale(Locale("ru")))
        assertEquals("README.zh-CN.md", AppLanguage.readmeAssetForLocale(Locale.SIMPLIFIED_CHINESE))
        assertEquals("README.zh-CN.md", AppLanguage.readmeAssetForLocale(Locale.TRADITIONAL_CHINESE))
    }

    @Test
    fun localizedFallbacksWorkWithoutAndroidContext() {
        ByeDpiPresets.PRESETS.forEach { preset ->
            assertTrue(preset.localizedLabel().isNotBlank())
            assertTrue(preset.localizedShortLabel().isNotBlank())
            assertTrue(preset.localizedSummary().isNotBlank())
        }
        SubscriptionFailureCategory.values().forEach { category ->
            assertTrue(TvOverlayFailureText.describeCategory(category).isNotBlank())
        }
    }
}
