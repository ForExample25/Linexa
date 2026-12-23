package com.fem.linexa.core.i18n

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import android.content.res.Configuration
import android.content.res.Resources
import android.os.LocaleList
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import com.fem.linexa.domain.settings.AppLanguage
import java.util.Locale

/**
 * Central locale resolver for the app's eleven languages (English, Persian,
 * Chinese, Hindi, Russian, Arabic, German, French, Spanish, Portuguese and
 * Japanese).
 *
 * This is deliberately a small, dependency-free object rather than an
 * `AppCompatDelegate` wrapper:
 *
 *  * The app is a Compose-only `ComponentActivity` app and does not depend on
 *    AppCompat, so `AppCompatDelegate.setApplicationLocales` is unavailable.
 *  * Per-app language storage on Android 13+ is opt-in and would not cover the
 *    API 28–32 range this app supports. A persisted preference that both the
 *    composition and non-composition callers can read is uniform on all of them.
 *
 * The root composable provides the localized context (and a locale-derived
 * layout direction) to the whole tree, so a language switch is immediate and
 * does not recreate the activity, interrupt a terminal, or touch any workspace
 * state. Non-composition callers — ViewModels producing messages, notifications,
 * the document provider — call [linexaString] / [localizedContext], which resolve
 * the same persisted preference at the point of use.
 *
 * Language and layout direction are connected by locale, not by a per-screen
 * flag: [localizedContext] applies the selected locale with
 * `setLayoutDirection(locale)`, so the platform configuration (dialogs, platform
 * views, `LocalConfiguration`) carries the locale's direction. The Compose root
 * derives `LocalLayoutDirection` from [layoutDirectionFor] once. Persian and
 * Arabic are the shipped right-to-left languages, so both get a genuinely
 * mirrored UI.
 *
 * Embedded-Linux surfaces are the deliberate exception: terminal, root/host
 * shell, command output, code editors, paths, VNC and remote-desktop pixels stay
 * left-to-right through `EmbeddedLinuxSurface`, which re-provides
 * `LocalLayoutDirection = Ltr` for its subtree only. They are LTR islands inside
 * an RTL application shell, not a global opt-out.
 *
 * Technical identifiers are intentionally not translated: language tags are
 * `en`/`fa`/`zh`/`hi`/`ru`/`ar`/`de`/`fr`/`es`/`pt`/`ja`, and system locales are
 * matched by their ISO language tag rather than by a display name.
 */
object AppLocale {

    const val PERSIAN_TAG = "fa"
    const val ENGLISH_TAG = "en"
    const val CHINESE_TAG = "zh"
    const val HINDI_TAG = "hi"
    const val RUSSIAN_TAG = "ru"
    const val ARABIC_TAG = "ar"
    const val GERMAN_TAG = "de"
    const val FRENCH_TAG = "fr"
    const val SPANISH_TAG = "es"
    const val PORTUGUESE_TAG = "pt"
    const val JAPANESE_TAG = "ja"

    /**
     * The single authoritative layout-direction mapping.
     *
     * [AppLanguage.SYSTEM] is resolved by [effectiveLanguage] before the root
     * composable asks this question, so it falls through to LTR (the documented
     * unsupported-device fallback) rather than guessing from a stale device
     * locale. Add a tag here only when that language's script is right-to-left;
     * screens and icons must never derive direction themselves.
     */
    fun layoutDirectionFor(language: AppLanguage): AppLayoutDirection =
        if (language.key in RIGHT_TO_LEFT_LANGUAGE_TAGS) {
            AppLayoutDirection.RTL
        } else {
            AppLayoutDirection.LTR
        }

    private val RIGHT_TO_LEFT_LANGUAGE_TAGS = setOf(PERSIAN_TAG, ARABIC_TAG)

    /** True when [languageTag] is written in Arabic script (Persian and Arabic). */
    fun usesArabicScript(languageTag: String): Boolean =
        languageTag.lowercase(Locale.ROOT) in RIGHT_TO_LEFT_LANGUAGE_TAGS

    /** The settings file/key shared with `SettingsRepositoryImpl`. */
    const val PREFS_FILE = "linexa_settings"
    const val KEY_APP_LANGUAGE = "app_language"

    /**
     * Read the persisted preference without constructing the repository.
     *
     * Needed by notification/service code and by the localized-context helper,
     * which can run before (or outside) any Hilt component is available. It is
     * the same key the repository writes, so there is exactly one source of
     * truth on disk.
     */
    fun readPreference(context: Context): AppLanguage {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        return AppLanguage.fromKey(prefs.getString(KEY_APP_LANGUAGE, null))
    }

    /**
     * Resolve [preference] to one of the supported languages.
     *
     * SYSTEM walks the device's locale list in priority order and takes the
     * first supported language. If none is supported the contract is English,
     * never the device's unsupported language (which would leave most strings
     * untranslated and the layout direction ambiguous).
     */
    fun effectiveLanguage(preference: AppLanguage, systemLocales: LocaleList): AppLanguage {
        if (preference.isExplicit) return preference
        for (index in 0 until systemLocales.size()) {
            when (systemLocales[index].language.lowercase(Locale.ROOT)) {
                PERSIAN_TAG -> return AppLanguage.PERSIAN
                ENGLISH_TAG -> return AppLanguage.ENGLISH
                CHINESE_TAG -> return AppLanguage.CHINESE
                HINDI_TAG -> return AppLanguage.HINDI
                RUSSIAN_TAG -> return AppLanguage.RUSSIAN
                ARABIC_TAG -> return AppLanguage.ARABIC
                GERMAN_TAG -> return AppLanguage.GERMAN
                FRENCH_TAG -> return AppLanguage.FRENCH
                SPANISH_TAG -> return AppLanguage.SPANISH
                PORTUGUESE_TAG -> return AppLanguage.PORTUGUESE
                JAPANESE_TAG -> return AppLanguage.JAPANESE
            }
        }
        return AppLanguage.ENGLISH
    }

    /** Convenience overload using the context's current configuration. */
    fun effectiveLanguage(context: Context, preference: AppLanguage): AppLanguage =
        effectiveLanguage(preference, context.resources.configuration.locales)

    fun localeFor(language: AppLanguage): Locale = when (language) {
        AppLanguage.PERSIAN -> Locale(PERSIAN_TAG)
        AppLanguage.CHINESE -> Locale(CHINESE_TAG)
        AppLanguage.HINDI -> Locale(HINDI_TAG)
        AppLanguage.RUSSIAN -> Locale(RUSSIAN_TAG)
        AppLanguage.ARABIC -> Locale(ARABIC_TAG)
        AppLanguage.GERMAN -> Locale(GERMAN_TAG)
        AppLanguage.FRENCH -> Locale(FRENCH_TAG)
        AppLanguage.SPANISH -> Locale(SPANISH_TAG)
        AppLanguage.PORTUGUESE -> Locale(PORTUGUESE_TAG)
        AppLanguage.JAPANESE -> Locale(JAPANESE_TAG)
        AppLanguage.ENGLISH, AppLanguage.SYSTEM -> Locale(ENGLISH_TAG)
    }

    /**
     * A context whose resources resolve strings in [preference].
     *
     * The returned context **wraps [context]** and overrides only resource/asset
     * resolution from a `createConfigurationContext` result. That distinction is
     * load-bearing: `createConfigurationContext` returns a bare `ContextImpl`
     * that is not a `ContextWrapper`, so callers such as `findActivity()` cannot
     * recover the Activity from it — the root composition would lose the host
     * and crash. Wrapping the original context keeps its services, content
     * resolver, theme and activity token intact while still resolving strings
     * (and `LocalConfiguration`) in [preference]'s locale.
     *
     * The layout-direction bit follows the selected locale. This is the single
     * place where a locale is turned into a `Configuration`, so every consumer
     * of the result — `LocalConfiguration`, platform views created from this
     * context, and non-composition callers — sees the same direction. Text
     * direction is not forced here: each string keeps its bidi rendering, and
     * the embedded-Linux surfaces opt out locally where LTR is technically
     * required.
     */
    fun localizedContext(context: Context, preference: AppLanguage): Context {
        val language = effectiveLanguage(context, preference)
        val locale = localeFor(language)
        val configuration = Configuration(context.resources.configuration).apply {
            setLocales(LocaleList(locale))
            // Derive the configuration's layout direction from the locale.
            // `Locale.ROOT` used to be passed here to force LTR; that global
            // opt-out is gone. Persian and Arabic now report RTL to the platform.
            setLayoutDirection(locale)
        }
        val localized = context.createConfigurationContext(configuration)
        return LocalizedResourcesContext(context, localized.resources)
    }

    /** Localize with the preference currently on disk. */
    fun localizedContext(context: Context): Context =
        localizedContext(context, readPreference(context))

    /**
     * Resolve a string in the app's selected language from any context.
     *
     * Use this in ViewModels, services, providers and other non-composition
     * callers. Composition code should use `stringResource`, which follows the
     * root-provided `LocalContext` and updates immediately.
     */
    fun string(context: Context, @StringRes resId: Int, vararg formatArgs: Any): String =
        localizedContext(context).getString(resId, *formatArgs)

    /**
     * Quantity-aware counterpart to [string].
     *
     * Uses `getQuantityString`, not `getString`, so each language's plural rules (Russian has four forms, Chinese one) are
     * the resource system's job rather than a hardcoded `(s)` suffix.
     */
    fun quantityString(
        context: Context,
        @PluralsRes resId: Int,
        quantity: Int,
        vararg formatArgs: Any
    ): String = localizedContext(context).resources
        .getQuantityString(resId, quantity, *formatArgs)
}

/**
 * The app-level layout direction for one supported language.
 *
 * Deliberately not Compose's `LayoutDirection`: `AppLocale` is also used by
 * services, notifications and JVM tests, and the mapping must be testable without
 * a Compose runtime. The composition root converts it once.
 */
enum class AppLayoutDirection { LTR, RTL }

/**
 * A context that keeps [base]'s identity (services, theme, content resolver,
 * activity token) and swaps only resource/asset resolution.
 *
 * This is deliberately a `ContextWrapper`: a bare `createConfigurationContext`
 * result is not part of the wrapper chain, so [findActivity] could not reach
 * the host Activity from it.
 */
private class LocalizedResourcesContext(
    base: Context,
    private val localized: Resources
) : ContextWrapper(base) {
    override fun getResources(): Resources = localized
    override fun getAssets(): AssetManager = localized.assets
}

/** The non-composition counterpart to Compose's `stringResource`. */
fun Context.linexaString(@StringRes resId: Int, vararg formatArgs: Any): String =
    AppLocale.string(this, resId, *formatArgs)

/** Quantity-aware counterpart to [linexaString]. */
fun Context.linexaQuantityString(
    @PluralsRes resId: Int,
    quantity: Int,
    vararg formatArgs: Any
): String = AppLocale.quantityString(this, resId, quantity, *formatArgs)

/**
 * Unwrap a `ContextWrapper` chain to its Activity, if any.
 *
 * The root composition provides a configuration-wrapped context as
 * `LocalContext`; a `ContextWrapper` around an Activity is not itself an
 * Activity, so callers that need the activity owner must unwrap explicitly.
 */
fun Context.findActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return current as? Activity
}
