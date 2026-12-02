package com.v2ray.ang.util

import com.v2ray.ang.AppConfig
import com.v2ray.ang.handler.MmkvManager

/**
 * Which per-profile buttons and three-dot menu items are shown, as picked by the user in
 * settings ("Управление кнопками"). Stored as JSON arrays of ids; an absent value means
 * "everything enabled".
 */
object UiButtonsManager {

    /** All manageable per-profile button ids, in display order. */
    val PROFILE_BUTTONS = listOf(
        AppConfig.PROFILE_BUTTON_PIN,
        AppConfig.PROFILE_BUTTON_SHARE,
        AppConfig.PROFILE_BUTTON_EDIT,
        AppConfig.PROFILE_BUTTON_REMOVE,
        AppConfig.PROFILE_BUTTON_WHOIS,
        AppConfig.PROFILE_BUTTON_MORE,
        AppConfig.PROFILE_BUTTON_GEO
    )

    /** All manageable three-dot menu item ids, in display order. */
    val MENU_ITEMS = listOf(
        AppConfig.MENU_ITEM_SEARCH,
        AppConfig.MENU_ITEM_ADD,
        AppConfig.MENU_ITEM_SUB_UPDATE,
        AppConfig.MENU_ITEM_REAL_PING_ALL,
        AppConfig.MENU_ITEM_REAL_PING_X5,
        AppConfig.MENU_ITEM_REAL_PING_X10,
        AppConfig.MENU_ITEM_REAL_PING_X30,
        AppConfig.MENU_ITEM_CHECK_LOCATIONS,
        AppConfig.MENU_ITEM_RESOLVE_IP,
        AppConfig.MENU_ITEM_MULTI_WHOIS,
        AppConfig.MENU_ITEM_SORT_RESULTS,
        AppConfig.MENU_ITEM_LOCATE,
        AppConfig.MENU_ITEM_EXPORT_ALL,
        AppConfig.MENU_ITEM_SERVICE_RESTART,
        AppConfig.MENU_ITEM_DEL_DUPLICATE,
        AppConfig.MENU_ITEM_DEL_INVALID,
        AppConfig.MENU_ITEM_DEL_ALL
    )

    private fun decode(key: String, all: List<String>): MutableSet<String> {
        val raw = MmkvManager.decodeSettingsString(key)
        if (raw.isNullOrBlank()) return all.toMutableSet()
        return try {
            @Suppress("UNCHECKED_CAST")
            val list = JsonUtil.fromJson(raw, List::class.java) as? List<*> ?: return all.toMutableSet()
            list.mapNotNull { it as? String }.toMutableSet()
        } catch (e: Exception) {
            all.toMutableSet()
        }
    }

    private fun encode(key: String, enabled: Set<String>) {
        MmkvManager.encodeSettings(key, JsonUtil.toJson(enabled.toList()))
    }

    /** Enabled per-profile button ids. */
    fun profileButtons(): MutableSet<String> {
        val raw = MmkvManager.decodeSettingsString(AppConfig.PREF_PROFILE_BUTTONS)
        if (raw == null) return mutableSetOf(AppConfig.PROFILE_BUTTON_PIN, AppConfig.PROFILE_BUTTON_GEO, AppConfig.PROFILE_BUTTON_MORE)
        val set = decode(AppConfig.PREF_PROFILE_BUTTONS, PROFILE_BUTTONS)
        // If "more" was not recorded in the legacy save, default it to enabled
        if (raw != null && !raw.contains(AppConfig.PROFILE_BUTTON_MORE) && !raw.contains("\"${AppConfig.PROFILE_BUTTON_MORE}\"")) {
            set.add(AppConfig.PROFILE_BUTTON_MORE)
        }
        return set
    }

    /** Enabled three-dot menu item ids. */
    fun menuItems(): MutableSet<String> = decode(AppConfig.PREF_MENU_ITEMS, MENU_ITEMS)

    fun saveProfileButtons(enabled: Set<String>) = encode(AppConfig.PREF_PROFILE_BUTTONS, enabled)

    fun saveMenuItems(enabled: Set<String>) = encode(AppConfig.PREF_MENU_ITEMS, enabled)

    fun isProfileButtonEnabled(id: String): Boolean = profileButtons().contains(id)

    fun isMenuItemEnabled(id: String): Boolean = menuItems().contains(id)

    /** Profile card font sizes (sp). */
    fun profileTitleTextSize(): Int =
        MmkvManager.decodeSettingsInt(AppConfig.PREF_PROFILE_TITLE_TEXT_SIZE, AppConfig.DEFAULT_PROFILE_TITLE_TEXT_SIZE)

    fun saveProfileTitleTextSize(size: Int) =
        MmkvManager.encodeSettings(AppConfig.PREF_PROFILE_TITLE_TEXT_SIZE, size)

    fun profileDetailsTextSize(): Int =
        MmkvManager.decodeSettingsInt(AppConfig.PREF_PROFILE_DETAILS_TEXT_SIZE, AppConfig.DEFAULT_PROFILE_DETAILS_TEXT_SIZE)

    fun saveProfileDetailsTextSize(size: Int) =
        MmkvManager.encodeSettings(AppConfig.PREF_PROFILE_DETAILS_TEXT_SIZE, size)

    /** Profile card vertical padding / height (dp). */
    fun profileCardHeight(): Int =
        MmkvManager.decodeSettingsInt(AppConfig.PREF_PROFILE_CARD_HEIGHT, AppConfig.DEFAULT_PROFILE_CARD_HEIGHT)

    fun saveProfileCardHeight(height: Int) =
        MmkvManager.encodeSettings(AppConfig.PREF_PROFILE_CARD_HEIGHT, height)
}
