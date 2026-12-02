package com.v2ray.ang.ui

import android.os.Bundle
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceScreen
import androidx.preference.SeekBarPreference
import androidx.preference.SwitchPreferenceCompat
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.util.UiButtonsManager

/**
 * "Управление кнопками": text size sliders and switches for every per-profile button
 * and every three-dot menu item.
 */
class ButtonsManageActivity : BaseActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentViewWithToolbar(R.layout.activity_buttons_manage, showHomeAsUp = true, title = getString(R.string.title_manage_buttons))
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragment_container, ButtonsManageFragment())
            .commit()
    }

    class ButtonsManageFragment : PreferenceFragmentCompat() {

        override fun onCreatePreferences(bundle: Bundle?, s: String?) {
            val context = requireContext()
            val screen: PreferenceScreen = preferenceManager.createPreferenceScreen(context)
            preferenceScreen = screen

            // 1. Text sizes and card height category
            val cardSettingsCategory = PreferenceCategory(context).apply {
                key = "cat_card_settings"
                title = getString(R.string.title_card_settings)
                isIconSpaceReserved = false
            }
            screen.addPreference(cardSettingsCategory)

            val curTitleSize = UiButtonsManager.profileTitleTextSize()
            val titlePref = SeekBarPreference(context).apply {
                key = AppConfig.PREF_PROFILE_TITLE_TEXT_SIZE
                title = getString(R.string.title_pref_profile_title_text_size)
                summary = getString(R.string.summary_pref_profile_title_text_size, curTitleSize)
                min = 10
                max = 26
                value = curTitleSize
                showSeekBarValue = true
                isIconSpaceReserved = false
                updatesContinuously = false
                setOnPreferenceChangeListener { _, newValue ->
                    val size = (newValue as? Int) ?: AppConfig.DEFAULT_PROFILE_TITLE_TEXT_SIZE
                    UiButtonsManager.saveProfileTitleTextSize(size)
                    summary = getString(R.string.summary_pref_profile_title_text_size, size)
                    true
                }
            }
            cardSettingsCategory.addPreference(titlePref)

            val curDetailsSize = UiButtonsManager.profileDetailsTextSize()
            val detailsPref = SeekBarPreference(context).apply {
                key = AppConfig.PREF_PROFILE_DETAILS_TEXT_SIZE
                title = getString(R.string.title_pref_profile_details_text_size)
                summary = getString(R.string.summary_pref_profile_details_text_size, curDetailsSize)
                min = 8
                max = 20
                value = curDetailsSize
                showSeekBarValue = true
                isIconSpaceReserved = false
                updatesContinuously = false
                setOnPreferenceChangeListener { _, newValue ->
                    val size = (newValue as? Int) ?: AppConfig.DEFAULT_PROFILE_DETAILS_TEXT_SIZE
                    UiButtonsManager.saveProfileDetailsTextSize(size)
                    summary = getString(R.string.summary_pref_profile_details_text_size, size)
                    true
                }
            }
            cardSettingsCategory.addPreference(detailsPref)

            val curHeight = UiButtonsManager.profileCardHeight()
            val heightPref = SeekBarPreference(context).apply {
                key = AppConfig.PREF_PROFILE_CARD_HEIGHT
                title = getString(R.string.title_pref_profile_card_height)
                summary = getString(R.string.summary_pref_profile_card_height, curHeight)
                min = 0
                max = 24
                value = curHeight
                showSeekBarValue = true
                isIconSpaceReserved = false
                updatesContinuously = false
                setOnPreferenceChangeListener { _, newValue ->
                    val height = (newValue as? Int) ?: AppConfig.DEFAULT_PROFILE_CARD_HEIGHT
                    UiButtonsManager.saveProfileCardHeight(height)
                    summary = getString(R.string.summary_pref_profile_card_height, height)
                    true
                }
            }
            cardSettingsCategory.addPreference(heightPref)

            // 2. Profile buttons category
            val enabledButtons = UiButtonsManager.profileButtons()
            val buttonsCategory = PreferenceCategory(context).apply {
                key = "cat_profile_buttons"
                title = getString(R.string.manage_profile_buttons)
                isIconSpaceReserved = false
            }
            screen.addPreference(buttonsCategory)

            val buttonPrefs = mutableListOf<SwitchPreferenceCompat>()

            val showAllPref = Preference(context).apply {
                key = "action_show_all_buttons"
                title = getString(R.string.btn_show_all_buttons)
                isIconSpaceReserved = false
                setOnPreferenceClickListener {
                    UiButtonsManager.saveProfileButtons(UiButtonsManager.PROFILE_BUTTONS.toSet())
                    buttonPrefs.forEach { it.isChecked = true }
                    true
                }
            }
            buttonsCategory.addPreference(showAllPref)

            val hideAllPref = Preference(context).apply {
                key = "action_hide_all_buttons"
                title = getString(R.string.btn_hide_all_buttons)
                isIconSpaceReserved = false
                setOnPreferenceClickListener {
                    UiButtonsManager.saveProfileButtons(emptySet())
                    buttonPrefs.forEach { it.isChecked = false }
                    true
                }
            }
            buttonsCategory.addPreference(hideAllPref)

            val buttonLabels = resources.getStringArray(R.array.profile_button_labels)
            UiButtonsManager.PROFILE_BUTTONS.forEachIndexed { index, id ->
                val pref = SwitchPreferenceCompat(context).apply {
                    key = "btn_manage_$id"
                    title = buttonLabels.getOrNull(index) ?: id
                    isChecked = enabledButtons.contains(id)
                    isIconSpaceReserved = false
                    setOnPreferenceChangeListener { _, newValue ->
                        val set = UiButtonsManager.profileButtons()
                        if (newValue == true) set.add(id) else set.remove(id)
                        UiButtonsManager.saveProfileButtons(set)
                        true
                    }
                }
                buttonPrefs.add(pref)
                buttonsCategory.addPreference(pref)
            }

            // 3. Menu items category
            val enabledMenu = UiButtonsManager.menuItems()
            val menuCategory = PreferenceCategory(context).apply {
                key = "cat_menu_items"
                title = getString(R.string.manage_menu_items)
                isIconSpaceReserved = false
            }
            screen.addPreference(menuCategory)

            val menuLabels = resources.getStringArray(R.array.menu_item_labels)
            UiButtonsManager.MENU_ITEMS.forEachIndexed { index, id ->
                val pref = SwitchPreferenceCompat(context).apply {
                    key = "menu_manage_$id"
                    title = menuLabels.getOrNull(index) ?: id
                    isChecked = enabledMenu.contains(id)
                    isIconSpaceReserved = false
                    setOnPreferenceChangeListener { _, newValue ->
                        val set = UiButtonsManager.menuItems()
                        if (newValue == true) set.add(id) else set.remove(id)
                        UiButtonsManager.saveMenuItems(set)
                        true
                    }
                }
                menuCategory.addPreference(pref)
            }
        }
    }
}
