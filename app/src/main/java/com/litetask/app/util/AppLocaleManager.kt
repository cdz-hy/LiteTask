package com.litetask.app.util

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.LocaleList
import java.util.Locale

/**
 * LiteTask 全局语言与区域管理器。
 *
 * 规则：
 * 1. 首选系统语言（默认 `MODE_SYSTEM`）：当系统语言为中文（`zh*`）时使用简体中文，
 *    系统语言为英语或其他任何语种时统一回落到英文（`en`）；
 * 2. 支持在设置中显式切换 `跟随系统`、`简体中文`、`English`；
 * 3. 同时兼容 Android 13+ 系统级 LocaleManager 与 Android 8–12 Context 包装，并在纯 JVM 单测环境安全降级。
 */
object AppLocaleManager {

    const val PREFS_NAME = "litetask_prefs"
    const val KEY_APP_LANGUAGE = "app_language"

    const val MODE_SYSTEM = "system"
    const val MODE_ZH = "zh"
    const val MODE_EN = "en"

    val VALID_MODES = setOf(MODE_SYSTEM, MODE_ZH, MODE_EN)

    @Volatile
    private var cachedPreference: String = MODE_SYSTEM

    @Volatile
    private var hasCachedPreference: Boolean = false

    @Volatile
    private var testOverrideMode: String? = null

    fun normalizePreference(raw: String?): String {
        val cleaned = raw?.trim()?.lowercase(Locale.ROOT) ?: return MODE_SYSTEM
        return when (cleaned) {
            MODE_ZH, "zh-cn", "zh_cn", "zh-hans", "chinese" -> MODE_ZH
            MODE_EN, "en-us", "en_us", "en-gb", "english" -> MODE_EN
            else -> MODE_SYSTEM
        }
    }

    /**
     * 核心解析规则：系统语言或显式设置 -> `"zh"` 或 `"en"`。
     * 中文时为 `"zh"`，其余全部语种（英文、日文、法文等）均解析为 `"en"`。
     */
    fun resolveLanguageCode(
        preference: String?,
        systemLocale: Locale = getSystemLocale()
    ): String {
        return when (normalizePreference(preference)) {
            MODE_ZH -> MODE_ZH
            MODE_EN -> MODE_EN
            else -> if (systemLocale.language.equals("zh", ignoreCase = true)) MODE_ZH else MODE_EN
        }
    }

    fun resolveLocale(
        preference: String?,
        systemLocale: Locale = getSystemLocale()
    ): Locale {
        return if (resolveLanguageCode(preference, systemLocale) == MODE_ZH) {
            Locale.SIMPLIFIED_CHINESE
        } else {
            Locale.ENGLISH
        }
    }

    fun getSystemLocale(): Locale {
        return try {
            val locales = Resources.getSystem()?.configuration?.locales
            if (locales != null && !locales.isEmpty) {
                locales[0]
            } else {
                Locale.getDefault()
            }
        } catch (_: Throwable) {
            Locale.getDefault()
        }
    }

    fun getSavedPreference(context: Context? = null): String {
        testOverrideMode?.let { return it }
        if (context != null) {
            val stored = try {
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(KEY_APP_LANGUAGE, MODE_SYSTEM)
            } catch (_: Throwable) {
                null
            }
            val normalized = normalizePreference(stored)
            cachedPreference = normalized
            hasCachedPreference = true
            return normalized
        }
        return if (hasCachedPreference) cachedPreference else MODE_SYSTEM
    }

    fun isChinese(context: Context? = null): Boolean {
        val pref = getSavedPreference(context)
        return resolveLanguageCode(pref, getSystemLocale()) == MODE_ZH
    }

    fun displayLocale(context: Context? = null): Locale {
        val pref = getSavedPreference(context)
        return resolveLocale(pref, getSystemLocale())
    }

    /**
     * 供 `attachBaseContext` 使用：将配置写入当前进程缓存并返回匹配目标语言的 Context。
     */
    fun wrapContext(base: Context): Context {
        val pref = getSavedPreference(base)
        val targetLocale = resolveLocale(pref, getSystemLocale())
        return applyLocaleToContext(base, targetLocale)
    }

    /**
     * 供 BroadcastReceiver、TileService、AppWidget 等无 attachBaseContext 钩子的组件获取本地化 Context。
     */
    fun localizedContext(context: Context): Context {
        val targetLocale = displayLocale(context)
        val currentLocale = try {
            val locales = context.resources.configuration.locales
            if (!locales.isEmpty) locales[0] else null
        } catch (_: Throwable) {
            null
        }
        if (currentLocale != null &&
            currentLocale.language.equals(targetLocale.language, ignoreCase = true) &&
            (targetLocale.language != "zh" || !ResourcesMatchEnglishOnly(context, targetLocale))
        ) {
            return applyLocaleToContext(context, targetLocale)
        }
        return applyLocaleToContext(context, targetLocale)
    }

    private fun ResourcesMatchEnglishOnly(context: Context, targetLocale: Locale): Boolean {
        return try {
            val current = context.resources.configuration.locales[0]
            current.language != targetLocale.language
        } catch (_: Throwable) {
            false
        }
    }

    private fun applyLocaleToContext(base: Context, targetLocale: Locale): Context {
        return try {
            val resConfig = Configuration(base.resources.configuration)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                resConfig.setLocales(LocaleList(targetLocale))
            }
            @Suppress("DEPRECATION")
            resConfig.locale = targetLocale
            base.createConfigurationContext(resConfig)
        } catch (_: Throwable) {
            base
        }
    }

    /**
     * 持久化并应用用户选定的语言模式。
     * @return 是否需要调用方手动执行 `Activity.recreate()`（Android 13+ 且经系统 LocaleManager 触发变更时由系统自动重建）。
     */
    fun applyAppLanguage(context: Context, preference: String): Boolean {
        val prevResolved = resolveLanguageCode(getSavedPreference(context), getSystemLocale())
        val normalized = normalizePreference(preference)
        val nextResolved = resolveLanguageCode(normalized, getSystemLocale())

        cachedPreference = normalized
        hasCachedPreference = true
        try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_APP_LANGUAGE, normalized)
                .commit()
        } catch (_: Throwable) {
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                val localeManager = context.getSystemService(LocaleManager::class.java)
                val targetList = when (normalized) {
                    MODE_ZH -> LocaleList.forLanguageTags("zh-CN")
                    MODE_EN -> LocaleList.forLanguageTags("en")
                    else -> LocaleList.getEmptyLocaleList()
                }
                if (localeManager != null && localeManager.applicationLocales != targetList) {
                    localeManager.applicationLocales = targetList
                    return false
                }
            } catch (_: Throwable) {
            }
        }
        return prevResolved != nextResolved
    }

    fun syncCacheFromPreference(preference: String) {
        cachedPreference = normalizePreference(preference)
        hasCachedPreference = true
    }

    /**
     * 仅用于纯 JVM 单元测试切换或清理语言环境（传 null 恢复跟随系统）。
     */
    fun setTestLanguageOverride(mode: String?) {
        testOverrideMode = mode?.let { normalizePreference(it) }
    }
}
