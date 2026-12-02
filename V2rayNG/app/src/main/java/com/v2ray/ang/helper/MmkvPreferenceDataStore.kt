package com.v2ray.ang.helper

import androidx.preference.PreferenceDataStore
import com.v2ray.ang.AppConfig
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsChangeManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.util.LogUtil

/**
 * PreferenceDataStore implementation that bridges AndroidX Preference framework to MMKV storage.
 * This ensures that all Preference UI operations read/write directly from/to MMKV,
 * avoiding inconsistencies between SharedPreferences and MMKV.
 */
class MmkvPreferenceDataStore : PreferenceDataStore() {

    override fun putString(key: String, value: String?) {
        MmkvManager.encodeSettings(key, value)
        notifySettingChanged(key)
    }

    override fun getString(key: String, defaultValue: String?): String? {
        return MmkvManager.decodeSettingsString(key, defaultValue)
    }

    override fun putInt(key: String, value: Int) {
        MmkvManager.encodeSettings(key, value)
        notifySettingChanged(key)
    }

    override fun getInt(key: String, defaultValue: Int): Int {
        return MmkvManager.decodeSettingsInt(key, defaultValue)
    }

    override fun putLong(key: String, value: Long) {
        MmkvManager.encodeSettings(key, value)
        notifySettingChanged(key)
    }

    override fun getLong(key: String, defaultValue: Long): Long {
        return MmkvManager.decodeSettingsLong(key, defaultValue)
    }

    override fun putFloat(key: String, value: Float) {
        MmkvManager.encodeSettings(key, value)
        notifySettingChanged(key)
    }

    override fun getFloat(key: String, defaultValue: Float): Float {
        return MmkvManager.decodeSettingsFloat(key, defaultValue)
    }

    override fun putBoolean(key: String, value: Boolean) {
        MmkvManager.encodeSettings(key, value)
        notifySettingChanged(key)
    }

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean {
        return MmkvManager.decodeSettingsBool(key, defaultValue)
    }

    override fun putStringSet(key: String, values: MutableSet<String>?) {
        if (values == null) {
            MmkvManager.encodeSettings(key, null as String?)
        } else {
            MmkvManager.encodeSettings(key, values)
        }
        notifySettingChanged(key)
    }

    override fun getStringSet(key: String, defaultValues: MutableSet<String>?): MutableSet<String>? {
        return MmkvManager.decodeSettingsStringSet(key) ?: defaultValues
    }

    // UI-only prefs: no VPN restart / tab rebuild needed
    private val uiOnlyPrefs = setOf(
        AppConfig.PREF_CUSTOM_BACKGROUND_ENABLED,
        AppConfig.PREF_CUSTOM_BACKGROUND_URI,
        AppConfig.PREF_CUSTOM_BACKGROUND_PICK,
        AppConfig.PREF_CUSTOM_BACKGROUND_BLUR,
        AppConfig.PREF_PANEL_BLUR_ENABLED,
        AppConfig.PREF_PANEL_TRANSPARENCY,
        AppConfig.PREF_PANEL_BLUR_STRENGTH,
        AppConfig.PREF_DYNAMIC_COLORS_ENABLED,
        AppConfig.PREF_DYNAMIC_COLORS_FROM_BACKGROUND,
        AppConfig.PREF_CUSTOM_FONT,
        AppConfig.PREF_CUSTOM_FONT_PATH,
        AppConfig.PREF_CUSTOM_FONT_NAME,
        AppConfig.PREF_CUSTOM_FONT_PICK,
        AppConfig.PREF_UI_MODE_NIGHT,
        AppConfig.PREF_LANGUAGE,
        AppConfig.PREF_LOGLEVEL,
        AppConfig.PREF_PROFILE_TITLE_TEXT_SIZE,
        AppConfig.PREF_PROFILE_DETAILS_TEXT_SIZE,
        AppConfig.PREF_PROFILE_CARD_HEIGHT,
        AppConfig.PREF_PROFILE_BUTTONS,
        AppConfig.PREF_MENU_ITEMS,
        // Read once when the app opens: toggling them must not restart a running tunnel.
        AppConfig.PREF_PING_ON_STARTUP,
        AppConfig.PREF_UPDATE_SUB_ON_STARTUP,
    )

    // Internal helper: notify other modules about setting changes
    private fun notifySettingChanged(key: String) {
        if (key == AppConfig.PREF_LOGLEVEL) {
            LogUtil.refreshLogLevel()
        }

        // Theme is locked to dark — ignore UI mode changes from prefs
        if (key == AppConfig.PREF_UI_MODE_NIGHT) {
            SettingsManager.setNightMode()
            return
        }

        if (key in uiOnlyPrefs) return

        // Notify listeners that require service restart or reinit
        SettingsChangeManager.makeRestartService()
        SettingsChangeManager.makeSetupGroupTab()
    }
}