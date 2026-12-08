package io.nekohasekai.sagernet.utils

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import java.util.Locale

/**
 * Application-wide localization coordinator for Phone UI, Android TV Leanback (`FragmentActivity`),
 * launcher/release screens (`ComponentActivity`), background services (`:bg`), and locale-aware
 * README assets.
 */
object AppLanguage {
    const val PREFS_NAME = "tunxbox_locale"
    const val PREF_KEY = "app_language"

    const val TAG_SYSTEM = ""
    const val TAG_EN = "en"
    const val TAG_RU = "ru"
    const val TAG_ZH_CN = "zh-CN"

    private val systemDefaultLocale: Locale = Locale.getDefault()

    fun normalizeTag(tag: String?): String {
        val raw = tag?.trim().orEmpty()
        if (raw.isEmpty() || raw.equals("system", ignoreCase = true) || raw.equals("auto", ignoreCase = true)) {
            return TAG_SYSTEM
        }
        return when (raw.lowercase(Locale.US).replace('_', '-')) {
            "en", "en-us", "en-gb" -> TAG_EN
            "ru", "ru-ru" -> TAG_RU
            "zh", "zh-cn", "zh-hans", "zh-hans-cn", "zh-rcn" -> TAG_ZH_CN
            else -> raw
        }
    }

    fun resolveLocale(tag: String?): Locale? {
        val normalized = normalizeTag(tag)
        if (normalized.isEmpty()) return null
        return when (normalized) {
            TAG_EN -> Locale.ENGLISH
            TAG_RU -> Locale("ru")
            TAG_ZH_CN -> Locale.SIMPLIFIED_CHINESE
            else -> Locale.forLanguageTag(normalized).takeIf { it.language.isNotBlank() }
        }
    }

    fun readmeAssetForLocale(locale: Locale?): String {
        val lang = locale?.language?.lowercase(Locale.US) ?: return "README.md"
        return when (lang) {
            "ru" -> "README.ru.md"
            "zh" -> "README.zh-CN.md"
            else -> "README.md"
        }
    }

    fun readStoredTag(context: Context): String {
        val prefs = context.applicationContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?: context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return normalizeTag(prefs.getString(PREF_KEY, TAG_SYSTEM))
    }

    fun writeStoredTag(context: Context, tag: String) {
        val normalized = normalizeTag(tag)
        val prefs = context.applicationContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?: context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(PREF_KEY, normalized).commit()
    }

    fun currentEffectiveTag(context: Context? = null): String {
        val dsTag = runCatching { normalizeTag(DataStore.appLanguage) }.getOrNull()
        if (!dsTag.isNullOrEmpty()) return dsTag
        if (context != null) {
            val stored = readStoredTag(context)
            if (stored.isNotEmpty()) return stored
        }
        return dsTag ?: TAG_SYSTEM
    }

    fun currentEffectiveLocale(context: Context? = null): Locale {
        resolveLocale(currentEffectiveTag(context))?.let { return it }
        val cfgLocale = runCatching {
            val ctx = context ?: SagerNet.application
            if (Build.VERSION.SDK_INT >= 24) {
                ctx.resources.configuration.locales.get(0)
            } else {
                @Suppress("DEPRECATION")
                ctx.resources.configuration.locale
            }
        }.getOrNull()
        return cfgLocale ?: Locale.getDefault()
    }

    fun wrapBaseContext(base: Context): Context {
        val tag = readStoredTag(base)
        val locale = resolveLocale(tag) ?: return base
        Locale.setDefault(locale)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        if (Build.VERSION.SDK_INT >= 24) {
            config.setLocales(LocaleList(locale))
        }
        return base.createConfigurationContext(config)
    }

    fun localizedContext(context: Context): Context {
        val tag = currentEffectiveTag(context)
        val locale = resolveLocale(tag) ?: return context
        val config = Configuration(context.resources.configuration)
        config.setLocale(locale)
        if (Build.VERSION.SDK_INT >= 24) {
            config.setLocales(LocaleList(locale))
        }
        return context.createConfigurationContext(config)
    }

    fun syncFromDataStoreOnStartup(context: Context) {
        val dsTag = runCatching { normalizeTag(DataStore.appLanguage) }.getOrDefault(TAG_SYSTEM)
        writeStoredTag(context, dsTag)
        applyProcessLocale(context, dsTag)
        applyAppCompatLocale(dsTag)
    }

    fun applyLanguageSelection(context: Context, rawTag: String) {
        val normalized = normalizeTag(rawTag)
        runCatching { DataStore.appLanguage = normalized }
        writeStoredTag(context, normalized)
        applyProcessLocale(context, normalized)
        applyAppCompatLocale(normalized)
    }

    private fun applyProcessLocale(context: Context, normalizedTag: String) {
        val locale = resolveLocale(normalizedTag) ?: systemDefaultLocale
        Locale.setDefault(locale)
        runCatching {
            val res = context.applicationContext?.resources ?: context.resources
            val config = Configuration(res.configuration)
            config.setLocale(locale)
            if (Build.VERSION.SDK_INT >= 24) {
                config.setLocales(LocaleList(locale))
            }
            @Suppress("DEPRECATION")
            res.updateConfiguration(config, res.displayMetrics)
        }
    }

    fun applyAppCompatLocale(normalizedTag: String) {
        runCatching {
            val locales = if (normalizedTag.isEmpty()) {
                LocaleListCompat.getEmptyLocaleList()
            } else {
                LocaleListCompat.forLanguageTags(normalizedTag)
            }
            AppCompatDelegate.setApplicationLocales(locales)
        }
    }

    /**
     * Resolves a localized string via Android resources if an Application context is available,
     * falling back safely to [fallback] when invoked from pure-JVM unit tests.
     */
    fun appString(@StringRes resId: Int, vararg formatArgs: Any, fallback: () -> String): String =
        string(context = null, resId = resId, formatArgs = formatArgs, fallback = fallback)

    fun string(
        context: Context?,
        @StringRes resId: Int,
        vararg formatArgs: Any,
        fallback: () -> String,
    ): String {
        return runCatching {
            val base = context ?: SagerNet.application
            val ctx = localizedContext(base)
            if (formatArgs.isEmpty()) ctx.getString(resId) else ctx.getString(resId, *formatArgs)
        }.getOrElse { fallback() }
    }
}
