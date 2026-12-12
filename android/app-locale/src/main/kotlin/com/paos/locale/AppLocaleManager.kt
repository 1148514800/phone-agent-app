package com.paos.locale

import android.content.Context
import android.text.format.DateFormat
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * Supported per-app language preferences shared across PAOS Phone Agent, Notes, and Todo.
 *
 * Uses Android's official [AppCompatDelegate.setApplicationLocales] + [LocaleListCompat]:
 * - Android 13+ (API 33+): syncs natively with system Per-App Language settings (`LocaleManager`).
 * - Android 8–12 (API 26–32): persists automatically via `AppLocalesMetadataHolderService` (`autoStoreLocales=true`).
 * - Never modifies global system locale; each independent PAOS APK stores its own language preference.
 */
enum class AppLanguageOption(
    val languageTag: String,
    @StringRes val labelRes: Int,
    val testTag: String
) {
    FOLLOW_SYSTEM(
        languageTag = "",
        labelRes = R.string.paos_lang_follow_system,
        testTag = "option_lang_system"
    ),
    SIMPLIFIED_CHINESE(
        languageTag = "zh-CN",
        labelRes = R.string.paos_lang_zh_cn,
        testTag = "option_lang_zh_cn"
    ),
    ENGLISH(
        languageTag = "en",
        labelRes = R.string.paos_lang_en,
        testTag = "option_lang_en"
    );

    fun toLocaleListCompat(): LocaleListCompat =
        if (languageTag.isEmpty()) LocaleListCompat.getEmptyLocaleList()
        else LocaleListCompat.forLanguageTags(languageTag)

    companion object {
        fun fromLocaleList(locales: LocaleListCompat): AppLanguageOption {
            if (locales.isEmpty) return FOLLOW_SYSTEM
            val primary = locales[0] ?: return FOLLOW_SYSTEM
            return fromLanguageTag(primary.toLanguageTag())
        }

        fun fromLanguageTag(tag: String?): AppLanguageOption {
            val normalized = tag?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return when {
                normalized.isEmpty() -> FOLLOW_SYSTEM
                normalized == "zh" ||
                    normalized.startsWith("zh-cn") ||
                    normalized.startsWith("zh-hans") ||
                    normalized.startsWith("zh_cn") -> SIMPLIFIED_CHINESE
                normalized == "en" || normalized.startsWith("en-") || normalized.startsWith("en_") -> ENGLISH
                else -> ENGLISH
            }
        }
    }
}

object AppLocaleManager {

    /** Returns the currently configured per-app language preference. */
    fun currentOption(): AppLanguageOption =
        AppLanguageOption.fromLocaleList(AppCompatDelegate.getApplicationLocales())

    /**
     * Applies [option] strictly to THIS application via [AppCompatDelegate.setApplicationLocales].
     * No-op if the requested option is already active (prevents unnecessary Activity recreation).
     */
    fun applyOption(option: AppLanguageOption): Boolean {
        val target = option.toLocaleListCompat()
        val current = AppCompatDelegate.getApplicationLocales()
        if (current.toLanguageTags() == target.toLanguageTags()) {
            return false
        }
        AppCompatDelegate.setApplicationLocales(target)
        return true
    }

    /** Returns the effective display [Locale] currently active for [context]. */
    fun activeLocale(context: Context): Locale {
        val locales = context.resources.configuration.locales
        return if (!locales.isEmpty) locales[0] else Locale.getDefault()
    }

    /** Creates a Context configured with the active per-app locale for notifications/background formatting. */
    fun createLocalizedContext(base: Context): Context {
        val appLocales = AppCompatDelegate.getApplicationLocales()
        val targetLocale = if (!appLocales.isEmpty) appLocales[0] else activeLocale(base)
        if (targetLocale == null) return base
        val cfg = android.content.res.Configuration(base.resources.configuration)
        cfg.setLocale(targetLocale)
        return base.createConfigurationContext(cfg)
    }

    /**
     * Formats an ISO-8601 timestamp string (both UTC `Z` and explicit offset `±HH:MM`)
     * into the device's live local timezone and active app locale.
     */
    fun formatIsoTimestamp(iso: String, context: Context): String {
        val trimmed = iso.trim()
        if (trimmed.isEmpty()) return trimmed
        return runCatching {
            val instant = runCatching { OffsetDateTime.parse(trimmed).toInstant() }
                .getOrElse { Instant.parse(trimmed) }
            val zoned = instant.atZone(ZoneId.systemDefault())
            val locale = activeLocale(context)
            val use24h = runCatching { DateFormat.is24HourFormat(context) }.getOrDefault(true)
            val pattern = when {
                locale.language == Locale.CHINESE.language && use24h -> "yyyy年M月d日 HH:mm"
                locale.language == Locale.CHINESE.language -> "yyyy年M月d日 a h:mm"
                use24h -> "MMM d, yyyy HH:mm"
                else -> "MMM d, yyyy h:mm a"
            }
            DateTimeFormatter.ofPattern(pattern, locale).format(zoned)
        }.getOrDefault(trimmed)
    }
}
