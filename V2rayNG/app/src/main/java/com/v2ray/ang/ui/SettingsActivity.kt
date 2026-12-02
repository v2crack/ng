package com.v2ray.ang.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SeekBarPreference
import androidx.preference.SwitchPreferenceCompat
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.multiprocess.RemoteWorkManager
import com.v2ray.ang.AngApplication
import com.v2ray.ang.AppConfig
import com.v2ray.ang.AppConfig.VPN
import com.v2ray.ang.R
import com.v2ray.ang.extension.toLongEx
import com.v2ray.ang.extension.toast
import com.v2ray.ang.extension.toastError
import com.v2ray.ang.handler.ByeDpiSplitRouting
import com.v2ray.ang.handler.GeoManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SubscriptionUpdater
import com.v2ray.ang.helper.MmkvPreferenceDataStore
import com.v2ray.ang.util.UiButtonsManager
import com.v2ray.ang.util.AppFontHelper
import com.v2ray.ang.util.DynamicColorHelper
import com.v2ray.ang.util.PanelBlurHelper
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

class SettingsActivity : BaseActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentViewWithToolbar(R.layout.activity_settings, showHomeAsUp = true, title = getString(R.string.title_settings))
    }

    class SettingsFragment : PreferenceFragmentCompat() {

        private lateinit var pickMediaLauncher: ActivityResultLauncher<Array<String>>
        private lateinit var pickFontLauncher: ActivityResultLauncher<Array<String>>

        private val localDns by lazy { findPreference<SwitchPreferenceCompat>(AppConfig.PREF_LOCAL_DNS_ENABLED) }
        private val fakeDns by lazy { findPreference<SwitchPreferenceCompat>(AppConfig.PREF_FAKE_DNS_ENABLED) }
        private val appendHttpProxy by lazy { findPreference<SwitchPreferenceCompat>(AppConfig.PREF_APPEND_HTTP_PROXY) }

        private val vpnDns by lazy { findPreference<EditTextPreference>(AppConfig.PREF_VPN_DNS) }
        private val vpnBypassLan by lazy { findPreference<ListPreference>(AppConfig.PREF_VPN_BYPASS_LAN) }
        private val vpnInterfaceAddress by lazy { findPreference<ListPreference>(AppConfig.PREF_VPN_INTERFACE_ADDRESS_CONFIG_INDEX) }
        private val vpnMtu by lazy { findPreference<EditTextPreference>(AppConfig.PREF_VPN_MTU) }

        private val mux by lazy { findPreference<SwitchPreferenceCompat>(AppConfig.PREF_MUX_ENABLED) }
        private val muxConcurrency by lazy { findPreference<EditTextPreference>(AppConfig.PREF_MUX_CONCURRENCY) }
        private val muxXudpConcurrency by lazy { findPreference<EditTextPreference>(AppConfig.PREF_MUX_XUDP_CONCURRENCY) }
        private val muxXudpQuic by lazy { findPreference<ListPreference>(AppConfig.PREF_MUX_XUDP_QUIC) }

        private val fragment by lazy { findPreference<SwitchPreferenceCompat>(AppConfig.PREF_FRAGMENT_ENABLED) }
        private val fragmentPackets by lazy { findPreference<ListPreference>(AppConfig.PREF_FRAGMENT_PACKETS) }
        private val fragmentLength by lazy { findPreference<EditTextPreference>(AppConfig.PREF_FRAGMENT_LENGTH) }
        private val fragmentInterval by lazy { findPreference<EditTextPreference>(AppConfig.PREF_FRAGMENT_INTERVAL) }

        private val autoUpdateCheck by lazy { findPreference<SwitchPreferenceCompat>(AppConfig.SUBSCRIPTION_AUTO_UPDATE) }
        private val autoUpdateInterval by lazy { findPreference<EditTextPreference>(AppConfig.SUBSCRIPTION_AUTO_UPDATE_INTERVAL) }
        private val mode by lazy { findPreference<ListPreference>(AppConfig.PREF_MODE) }
        private val socksPort by lazy { findPreference<EditTextPreference>(AppConfig.PREF_SOCKS_PORT) }
        private val dynamicSocksPort by lazy { findPreference<SwitchPreferenceCompat>(AppConfig.PREF_DYNAMIC_SOCKS_PORT) }

        private val hevTunLogLevel by lazy { findPreference<ListPreference>(AppConfig.PREF_HEV_TUNNEL_LOGLEVEL) }
        private val hevTunRwTimeout by lazy { findPreference<EditTextPreference>(AppConfig.PREF_HEV_TUNNEL_RW_TIMEOUT) }
        private val useHevTun by lazy { findPreference<SwitchPreferenceCompat>(AppConfig.PREF_USE_HEV_TUNNEL) }

        private val fontMimeTypes = arrayOf(
            "font/ttf",
            "font/otf",
            "application/x-font-ttf",
            "application/x-font-otf",
            "application/octet-stream",
            "*/*"
        )

        override fun onCreatePreferences(bundle: Bundle?, s: String?) {
            preferenceManager.preferenceDataStore = MmkvPreferenceDataStore()

            addPreferencesFromResource(R.xml.pref_settings)
            findPreference<Preference>("pref_ready_themes")?.setOnPreferenceClickListener {
                startActivity(Intent(requireContext(), WelcomeActivity::class.java).putExtra(WelcomeActivity.THEMES_ONLY, true))
                true
            }

            // Инициализация лаунчера после привязки к Activity
            pickMediaLauncher = registerForActivityResult(
                ActivityResultContracts.OpenDocument()
            ) { uri: Uri? ->
                uri?.let { picked ->
                    val mime = try {
                        requireActivity().contentResolver.getType(picked)
                    } catch (_: Exception) {
                        null
                    }
                    if (mime?.startsWith("video") == true) {
                        // Video: keep content URI (no pre-blur)
                        try {
                            val takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                            requireActivity().contentResolver.takePersistableUriPermission(picked, takeFlags)
                        } catch (e: Exception) {
                            e.printStackTrace()
                        }
                        MmkvManager.encodeSettings(AppConfig.PREF_CUSTOM_BACKGROUND_URI, picked.toString())
                        findPreference<Preference>(AppConfig.PREF_CUSTOM_BACKGROUND_PICK)?.summary =
                            "Видео (без размытия)"
                        requireContext().toast("Видео-фон сохранён")
                    } else {
                        // Image: copy into app files, then bake blur if needed
                        val path = com.v2ray.ang.util.BackgroundBlurHelper.importOriginalImage(
                            requireContext(),
                            picked
                        )
                        if (path != null) {
                            // The cached backdrop belongs to the previous wallpaper.
                            com.v2ray.ang.util.PanelBlurHelper.releaseBitmap()
                            val level = MmkvManager.decodeSettingsInt(
                                AppConfig.PREF_CUSTOM_BACKGROUND_BLUR,
                                0
                            )
                            // Pre-render blur off UI thread
                            Thread {
                                com.v2ray.ang.util.BackgroundBlurHelper.ensureDisplayImage(
                                    requireContext().applicationContext,
                                    level
                                )
                            }.start()
                            findPreference<Preference>(AppConfig.PREF_CUSTOM_BACKGROUND_PICK)?.summary =
                                "Фото сохранено в приложении"
                            requireContext().toast("Фон сохранён")
                        } else {
                            requireContext().toastError("Не удалось сохранить изображение")
                        }
                    }
                }
            }

            val pickBgPref = findPreference<Preference>(AppConfig.PREF_CUSTOM_BACKGROUND_PICK)
            pickBgPref?.setOnPreferenceClickListener {
                pickMediaLauncher.launch(arrayOf("image/*", "video/*"))
                true
            }
            val storedBg = MmkvManager.decodeSettingsString(AppConfig.PREF_CUSTOM_BACKGROUND_URI)
            pickBgPref?.summary = when {
                storedBg.isNullOrBlank() -> "Нажмите, чтобы выбрать файл"
                storedBg.startsWith("content://") -> "Видео / внешний файл"
                else -> "Фото сохранено в приложении"
            }

            val blurBgPref = findPreference<SeekBarPreference>(AppConfig.PREF_CUSTOM_BACKGROUND_BLUR)
            blurBgPref?.setOnPreferenceChangeListener { preference, newValue ->
                val level = (newValue as? Int) ?: 0
                preference.summary = blurSummary(level)
                // Bake blur into a file once (not realtime)
                Thread {
                    com.v2ray.ang.util.BackgroundBlurHelper.ensureDisplayImage(
                        requireContext().applicationContext,
                        level
                    )
                }.start()
                requireContext().toast("Размытие $level% — применится на главном экране")
                true
            }
            blurBgPref?.summary = blurSummary(
                MmkvManager.decodeSettingsInt(AppConfig.PREF_CUSTOM_BACKGROUND_BLUR, 0)
            )

            val customBgEnabled = findPreference<SwitchPreferenceCompat>(AppConfig.PREF_CUSTOM_BACKGROUND_ENABLED)
            fun updateCustomBgPrefsEnabled(enabled: Boolean) {
                pickBgPref?.isEnabled = enabled
                blurBgPref?.isEnabled = enabled
            }
            updateCustomBgPrefsEnabled(
                MmkvManager.decodeSettingsBool(AppConfig.PREF_CUSTOM_BACKGROUND_ENABLED, false)
            )
            customBgEnabled?.setOnPreferenceChangeListener { _, newValue ->
                val enabled = newValue as Boolean
                updateCustomBgPrefsEnabled(enabled)
                updatePanelBlurPrefsEnabled()
                // The panel palette depends on whether a custom background is on.
                DynamicColorHelper.invalidate()
                refreshDynamicColorStates()
                true
            }

            setupPanelBlurPreferences()
            setupDynamicColorPreferences()
            setupDefaultSubscriptionPreference()
            setupGeoApiPreferences()
            setupCardPreferences()

            // Theme picker disabled — force dark
            findPreference<ListPreference>(AppConfig.PREF_UI_MODE_NIGHT)?.apply {
                isEnabled = false
                isSelectable = false
                value = "2"
                summary = "Временно недоступно — используется тёмная тема"
            }

            setupCustomFontPreferences()

            initPreferenceSummaries()
            setupByeDpiDomainPreferences()

            localDns?.setOnPreferenceChangeListener { _, any ->
                updateLocalDns(any as Boolean)
                true
            }

            mux?.setOnPreferenceChangeListener { _, newValue ->
                updateMux(newValue as Boolean)
                true
            }
            muxConcurrency?.setOnPreferenceChangeListener { _, newValue ->
                updateMuxConcurrency(newValue as String)
                true
            }
            muxXudpConcurrency?.setOnPreferenceChangeListener { _, newValue ->
                updateMuxXudpConcurrency(newValue as String)
                true
            }

            fragment?.setOnPreferenceChangeListener { _, newValue ->
                updateFragment(newValue as Boolean)
                true
            }

            autoUpdateCheck?.setOnPreferenceChangeListener { _, newValue ->
                val value = newValue as Boolean
                autoUpdateCheck?.isChecked = value
                autoUpdateInterval?.isEnabled = value
                autoUpdateInterval?.text?.toLongEx()?.let {
                    if (newValue) configureUpdateTask(it) else cancelUpdateTask()
                }
                true
            }

            mode?.setOnPreferenceChangeListener { pref, newValue ->
                val valueStr = newValue.toString()
                (pref as? ListPreference)?.let { lp ->
                    val idx = lp.findIndexOfValue(valueStr)
                    lp.summary = if (idx >= 0) lp.entries[idx] else valueStr
                }
                updateMode(valueStr)
                true
            }
            mode?.dialogLayoutResource = R.layout.preference_with_help_link

            useHevTun?.setOnPreferenceChangeListener { _, newValue ->
                updateHevTunSettings(newValue as Boolean)
                true
            }

            dynamicSocksPort?.setOnPreferenceChangeListener { _, newValue ->
                updateDynamicSocksPort(newValue as Boolean)
                true
            }
        }

        private fun setupByeDpiDomainPreferences() {
            val domains = findPreference<EditTextPreference>(ByeDpiSplitRouting.DOMAINS)
            val regex = findPreference<EditTextPreference>(ByeDpiSplitRouting.REGEX_DOMAINS)
            regex?.setOnBindEditTextListener { input ->
                input.inputType = android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                    android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                input.minLines = 3
                input.maxLines = 8
            }
            domains?.setOnPreferenceChangeListener { pref, value ->
                val text = value.toString()
                val valid = runCatching { ByeDpiSplitRouting.matchers(text, regex?.text.orEmpty()) }.isSuccess
                if (valid) pref.summary = text
                else requireContext().toast(
                    if (text.isBlank()) R.string.byedpi_split_empty else R.string.byedpi_split_invalid
                )
                valid
            }
            regex?.setOnPreferenceChangeListener { pref, value ->
                val text = value.toString()
                val valid = runCatching {
                    ByeDpiSplitRouting.matchers(domains?.text ?: ByeDpiSplitRouting.DEFAULT_DOMAINS, text)
                }.isSuccess
                if (valid) pref.summary = text
                else requireContext().toast(
                    if (text.isBlank()) R.string.byedpi_split_empty else R.string.byedpi_split_regex_invalid
                )
                valid
            }
        }

        private fun initPreferenceSummaries() {
            fun updateSummary(pref: Preference) {
                when (pref) {
                    is EditTextPreference -> {
                        if (pref.key == AppConfig.PREF_SOCKS_PASSWORD) {
                            pref.summary = if (pref.text.isNullOrEmpty()) "" else "******"
                        } else {
                            pref.summary = pref.text.orEmpty()
                        }
                        pref.setOnPreferenceChangeListener { p, newValue ->
                            if (p.key == AppConfig.PREF_SOCKS_PASSWORD) {
                                p.summary = if ((newValue as? String).isNullOrEmpty()) "" else "******"
                            } else {
                                p.summary = (newValue as? String).orEmpty()
                            }
                            true
                        }
                    }

                    is ListPreference -> {
                        // Custom font has its own change listener / summary
                        if (pref.key == AppConfig.PREF_CUSTOM_FONT) return
                        pref.summary = pref.entry ?: ""
                        pref.setOnPreferenceChangeListener { p, newValue ->
                            val lp = p as ListPreference
                            val idx = lp.findIndexOfValue(newValue as? String)
                            lp.summary = (if (idx >= 0) lp.entries[idx] else newValue) as CharSequence?
                            true
                        }
                    }

                    is SwitchPreferenceCompat -> {
                    }
                }
            }

            fun traverse(group: androidx.preference.PreferenceGroup) {
                for (i in 0 until group.preferenceCount) {
                    when (val p = group.getPreference(i)) {
                        is androidx.preference.PreferenceGroup -> traverse(p)
                        else -> updateSummary(p)
                    }
                }
            }

            preferenceScreen?.let { traverse(it) }
        }

        override fun onStart() {
            super.onStart()
            updateHevTunSettings(MmkvManager.decodeSettingsBool(AppConfig.PREF_USE_HEV_TUNNEL, true))
            updateMode(MmkvManager.decodeSettingsString(AppConfig.PREF_MODE, VPN))
            updateMux(MmkvManager.decodeSettingsBool(AppConfig.PREF_MUX_ENABLED, false))
            updateFragment(MmkvManager.decodeSettingsBool(AppConfig.PREF_FRAGMENT_ENABLED, false))
            autoUpdateInterval?.isEnabled = MmkvManager.decodeSettingsBool(AppConfig.SUBSCRIPTION_AUTO_UPDATE, false)
            updateDynamicSocksPort(MmkvManager.decodeSettingsBool(AppConfig.PREF_DYNAMIC_SOCKS_PORT, false))
        }

        private fun updateMode(value: String?) {
            val vpn = value == VPN
            localDns?.isEnabled = vpn
            fakeDns?.isEnabled = vpn
            appendHttpProxy?.isEnabled = vpn
            vpnDns?.isEnabled = vpn
            vpnBypassLan?.isEnabled = vpn
            vpnInterfaceAddress?.isEnabled = vpn
            vpnMtu?.isEnabled = vpn
            useHevTun?.isEnabled = vpn
            updateHevTunSettings(false)
            if (vpn) {
                updateLocalDns(MmkvManager.decodeSettingsBool(AppConfig.PREF_LOCAL_DNS_ENABLED, false))
                updateHevTunSettings(MmkvManager.decodeSettingsBool(AppConfig.PREF_USE_HEV_TUNNEL, false))
            }
        }

        private fun updateLocalDns(enabled: Boolean) {
            fakeDns?.isEnabled = enabled
            vpnDns?.isEnabled = !enabled
        }

        private fun configureUpdateTask(interval: Long) {
            val rw = RemoteWorkManager.getInstance(AngApplication.application)
            rw.cancelUniqueWork(AppConfig.SUBSCRIPTION_UPDATE_TASK_NAME)
            rw.enqueueUniquePeriodicWork(
                AppConfig.SUBSCRIPTION_UPDATE_TASK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                PeriodicWorkRequest.Builder(
                    SubscriptionUpdater.UpdateTask::class.java,
                    interval,
                    TimeUnit.MINUTES
                ).apply {
                    setInitialDelay(interval, TimeUnit.MINUTES)
                }.build()
            )
        }

        private fun cancelUpdateTask() {
            val rw = RemoteWorkManager.getInstance(AngApplication.application)
            rw.cancelUniqueWork(AppConfig.SUBSCRIPTION_UPDATE_TASK_NAME)
        }

        private fun updateMux(enabled: Boolean) {
            muxConcurrency?.isEnabled = enabled
            muxXudpConcurrency?.isEnabled = enabled
            muxXudpQuic?.isEnabled = enabled
            if (enabled) {
                updateMuxConcurrency(MmkvManager.decodeSettingsString(AppConfig.PREF_MUX_CONCURRENCY, "8"))
                updateMuxXudpConcurrency(MmkvManager.decodeSettingsString(AppConfig.PREF_MUX_XUDP_CONCURRENCY, "8"))
            }
        }

        private fun updateMuxConcurrency(value: String?) {
            val concurrency = value?.toIntOrNull() ?: 8
            muxConcurrency?.summary = concurrency.toString()
        }

        private fun updateMuxXudpConcurrency(value: String?) {
            if (value == null) {
                muxXudpQuic?.isEnabled = true
            } else {
                val concurrency = value.toIntOrNull() ?: 8
                muxXudpConcurrency?.summary = concurrency.toString()
                muxXudpQuic?.isEnabled = concurrency >= 0
            }
        }

        private fun updateFragment(enabled: Boolean) {
            fragmentPackets?.isEnabled = enabled
            fragmentLength?.isEnabled = enabled
            fragmentInterval?.isEnabled = enabled
        }

        private fun updateDynamicSocksPort(enabled: Boolean) {
            socksPort?.isEnabled = !enabled
        }

        private fun updateHevTunSettings(enabled: Boolean) {
            hevTunLogLevel?.isEnabled = enabled
            hevTunRwTimeout?.isEnabled = enabled
        }

        private fun blurSummary(level: Int): String {
            val value = level.coerceIn(0, 100)
            return if (value == 0) {
                "Без размытия"
            } else {
                "Уровень: $value"
            }
        }

        private fun panelTransparencySummary(level: Int): String {
            val value = level.coerceIn(0, 100)
            return if (value == 0) {
                "0 — панели непрозрачные"
            } else {
                "Прозрачность: $value%"
            }
        }

        /** Panel blur strength: 0 = almost sharp, 100 = heavy frosted glass. */
        private fun panelBlurStrengthSummary(value: Int): String {
            val v = value.coerceIn(0, 100)
            return when {
                v == 0 -> "0 — почти без размытия"
                v < 35 -> "Слабое: $v%"
                v < 70 -> "Среднее: $v%"
                else -> "Сильное: $v%"
            }
        }

        /**
         * Builds the "start on this subscription" picker from the subscriptions that exist now.
         *
         * The list cannot live in XML: subscriptions are created and removed by the user, so the
         * entries are generated here on every open. The first entry is an explicit "as last time"
         * option, which is also the value that means "no preference" in storage.
         */
        private fun setupDefaultSubscriptionPreference() {
            val pref = findPreference<ListPreference>(AppConfig.PREF_DEFAULT_SUBSCRIPTION_ID)
                ?: return

            val subscriptions = MmkvManager.decodeSubscriptions()
            val labels = mutableListOf("Как в прошлый раз")
            val values = mutableListOf("")
            subscriptions.forEach { sub ->
                labels.add(sub.subscription.remarks)
                values.add(sub.guid)
            }
            // The ByeDPI page is offered here too: it is a page the user can land on at launch,
            // even though it is not a subscription.
            labels.add(getString(R.string.bye_dpi_title))
            values.add(AppConfig.PREF_VALUE_BYEDPI)

            pref.entries = labels.toTypedArray()
            pref.entryValues = values.toTypedArray()

            // A stored id that no longer exists would leave the picker showing nothing.
            val stored = MmkvManager
                .decodeSettingsString(AppConfig.PREF_DEFAULT_SUBSCRIPTION_ID)
                .orEmpty()
            if (stored.isNotEmpty() && !values.contains(stored)) {
                MmkvManager.encodeSettings(AppConfig.PREF_DEFAULT_SUBSCRIPTION_ID, "")
                pref.value = ""
            } else {
                pref.value = stored
            }
            pref.summary = labels[values.indexOf(pref.value).coerceAtLeast(0)]

            pref.setOnPreferenceChangeListener { preference, newValue ->
                val id = (newValue as? String).orEmpty()
                val index = values.indexOf(id).coerceAtLeast(0)
                (preference as ListPreference).summary = labels[index]
                MmkvManager.encodeSettings(AppConfig.PREF_DEFAULT_SUBSCRIPTION_ID, id)
                true
            }
        }

        override fun onResume() {
            super.onResume()
            // Keep sliders in sync if changed in ButtonsManageActivity
            val titlePref = findPreference<SeekBarPreference>(AppConfig.PREF_PROFILE_TITLE_TEXT_SIZE)
            val detailsPref = findPreference<SeekBarPreference>(AppConfig.PREF_PROFILE_DETAILS_TEXT_SIZE)
            val heightPref = findPreference<SeekBarPreference>(AppConfig.PREF_PROFILE_CARD_HEIGHT)
            val curTitle = UiButtonsManager.profileTitleTextSize()
            val curDetails = UiButtonsManager.profileDetailsTextSize()
            val curHeight = UiButtonsManager.profileCardHeight()
            titlePref?.value = curTitle
            titlePref?.summary = getString(R.string.summary_pref_profile_title_text_size, curTitle)
            detailsPref?.value = curDetails
            detailsPref?.summary = getString(R.string.summary_pref_profile_details_text_size, curDetails)
            heightPref?.value = curHeight
            heightPref?.summary = getString(R.string.summary_pref_profile_card_height, curHeight)
        }

        /** Setup preferences for profile card text sizes, card height and buttons management. */
        private fun setupCardPreferences() {
            val titlePref = findPreference<SeekBarPreference>(AppConfig.PREF_PROFILE_TITLE_TEXT_SIZE)
            val detailsPref = findPreference<SeekBarPreference>(AppConfig.PREF_PROFILE_DETAILS_TEXT_SIZE)
            val heightPref = findPreference<SeekBarPreference>(AppConfig.PREF_PROFILE_CARD_HEIGHT)

            fun updateTitleSummary(value: Int) {
                titlePref?.summary = getString(R.string.summary_pref_profile_title_text_size, value)
            }
            fun updateDetailsSummary(value: Int) {
                detailsPref?.summary = getString(R.string.summary_pref_profile_details_text_size, value)
            }
            fun updateHeightSummary(value: Int) {
                heightPref?.summary = getString(R.string.summary_pref_profile_card_height, value)
            }

            val curTitle = UiButtonsManager.profileTitleTextSize()
            val curDetails = UiButtonsManager.profileDetailsTextSize()
            val curHeight = UiButtonsManager.profileCardHeight()
            titlePref?.value = curTitle
            detailsPref?.value = curDetails
            heightPref?.value = curHeight
            updateTitleSummary(curTitle)
            updateDetailsSummary(curDetails)
            updateHeightSummary(curHeight)

            titlePref?.setOnPreferenceChangeListener { _, newValue ->
                val size = (newValue as? Int) ?: AppConfig.DEFAULT_PROFILE_TITLE_TEXT_SIZE
                UiButtonsManager.saveProfileTitleTextSize(size)
                updateTitleSummary(size)
                true
            }

            detailsPref?.setOnPreferenceChangeListener { _, newValue ->
                val size = (newValue as? Int) ?: AppConfig.DEFAULT_PROFILE_DETAILS_TEXT_SIZE
                UiButtonsManager.saveProfileDetailsTextSize(size)
                updateDetailsSummary(size)
                true
            }

            heightPref?.setOnPreferenceChangeListener { _, newValue ->
                val height = (newValue as? Int) ?: AppConfig.DEFAULT_PROFILE_CARD_HEIGHT
                UiButtonsManager.saveProfileCardHeight(height)
                updateHeightSummary(height)
                true
            }

            findPreference<Preference>("pref_manage_buttons")?.setOnPreferenceClickListener {
                startActivity(Intent(requireContext(), ButtonsManageActivity::class.java))
                true
            }
            findPreference<Preference>("pref_manage_buttons_advanced")?.setOnPreferenceClickListener {
                startActivity(Intent(requireContext(), ButtonsManageActivity::class.java))
                true
            }
        }

        /**
         * Geo API controls: the URL template, a picker with ready-made services and a test button.
         * The picker exists because typing a JSON endpoint from memory is where custom-API support
         * usually stops being usable.
         */
        private fun setupGeoApiPreferences() {
            val urlPref = findPreference<EditTextPreference>(AppConfig.PREF_GEO_API_URL)
            fun showUrlSummary(url: String = GeoManager.geoApiUrl()) {
                urlPref?.summary = if (url.length > 110) url.take(107) + "…" else url
            }
            showUrlSummary()

            urlPref?.setOnPreferenceChangeListener { preference, newValue ->
                val url = (newValue as? String)?.trim().orEmpty()
                if (url.isNotEmpty() &&
                    !url.startsWith("http://", true) &&
                    !url.startsWith("https://", true)
                ) {
                    requireContext().toastError("URL должен начинаться с http:// или https://")
                    return@setOnPreferenceChangeListener false
                }
                val effective = url.ifEmpty { AppConfig.GEO_API_URL }
                preference.summary = if (effective.length > 110) effective.take(107) + "…" else effective
                if (!effective.contains("{ip}", true)) {
                    requireContext().toast(getString(R.string.toast_geo_api_client_only))
                }
                true
            }

            findPreference<Preference>("pref_geo_api_pick")?.setOnPreferenceClickListener {
                val urls = AppConfig.GEO_API_PRESETS
                val labels = AppConfig.GEO_API_PRESET_LABELS.toMutableList()
                labels.add("Свой URL…")
                AlertDialog.Builder(requireContext())
                    .setTitle(R.string.title_pref_geo_api_pick)
                    .setItems(labels.toTypedArray()) { dialog, which ->
                        dialog.dismiss()
                        if (which in urls.indices) {
                            val url = urls[which]
                            MmkvManager.encodeSettings(AppConfig.PREF_GEO_API_URL, url)
                            urlPref?.text = url
                            showUrlSummary(url)
                            if (!url.contains("{ip}", true)) {
                                requireContext().toast(getString(R.string.toast_geo_api_client_only))
                            }
                        } else {
                            urlPref?.performClick()
                        }
                    }
                    .show()
                true
            }

            findPreference<Preference>("pref_geo_api_test")?.setOnPreferenceClickListener {
                testGeoApi()
                true
            }
        }

        /** Queries the configured API and reports the answer in the preference summary. */
        private fun testGeoApi() {
            val testPref = findPreference<Preference>("pref_geo_api_test") ?: return
            val perHost = GeoManager.supportsTarget()
            val target = if (perHost) "1.1.1.1" else null
            testPref.summary = getString(R.string.toast_geo_testing)
            lifecycleScope.launch {
                val info = withContext(Dispatchers.IO) {
                    GeoManager.lookup(target, allowBuiltinFallback = false)
                }
                val code = info?.countryCode
                if (code != null) {
                    val address = info.ip ?: target ?: "your IP"
                    val message = getString(R.string.toast_geo_test_ok, code, address)
                    testPref.summary = message
                    requireContext().toast(message)
                } else {
                    testPref.summary = getString(R.string.toast_geo_test_failed)
                    requireContext().toastError(getString(R.string.toast_geo_test_failed))
                }
            }
        }

        /** Translucent panels only make sense together with a custom background. */
        private fun updatePanelBlurPrefsEnabled() {
            val bgEnabled =
                MmkvManager.decodeSettingsBool(AppConfig.PREF_CUSTOM_BACKGROUND_ENABLED, false)
            val panelEnabled =
                MmkvManager.decodeSettingsBool(AppConfig.PREF_PANEL_BLUR_ENABLED, false)

            findPreference<SwitchPreferenceCompat>(AppConfig.PREF_PANEL_BLUR_ENABLED)?.apply {
                isEnabled = bgEnabled
                if (!bgEnabled) {
                    summary = "Сначала включите кастомный фон выше"
                } else {
                    summary =
                        "Панели со списком ключей, шапка, вкладки и нижняя панель — с размытием фона приложения"
                }
            }
            val active = bgEnabled && panelEnabled
            findPreference<SeekBarPreference>(AppConfig.PREF_PANEL_TRANSPARENCY)?.isEnabled = active
            findPreference<SeekBarPreference>(AppConfig.PREF_PANEL_BLUR_STRENGTH)?.isEnabled = active
        }

        private fun setupPanelBlurPreferences() {
            val panelSwitch =
                findPreference<SwitchPreferenceCompat>(AppConfig.PREF_PANEL_BLUR_ENABLED)
            val transparencyPref =
                findPreference<SeekBarPreference>(AppConfig.PREF_PANEL_TRANSPARENCY)
            val strengthPref =
                findPreference<SeekBarPreference>(AppConfig.PREF_PANEL_BLUR_STRENGTH)

            panelSwitch?.setOnPreferenceChangeListener { _, newValue ->
                val enabled = newValue as Boolean
                val bgEnabled = MmkvManager.decodeSettingsBool(
                    AppConfig.PREF_CUSTOM_BACKGROUND_ENABLED, false
                )
                transparencyPref?.isEnabled = enabled && bgEnabled
                strengthPref?.isEnabled = enabled && bgEnabled
                if (enabled) {
                    requireContext().toast("Блюр панелей включён")
                }
                true
            }

            transparencyPref?.summary = panelTransparencySummary(
                MmkvManager.decodeSettingsInt(AppConfig.PREF_PANEL_TRANSPARENCY, 40)
            )
            transparencyPref?.setOnPreferenceChangeListener { preference, newValue ->
                val level = (newValue as? Int) ?: 0
                preference.summary = panelTransparencySummary(level)
                true
            }

            strengthPref?.summary = panelBlurStrengthSummary(
                MmkvManager.decodeSettingsInt(AppConfig.PREF_PANEL_BLUR_STRENGTH, 70)
            )
            strengthPref?.setOnPreferenceChangeListener { preference, newValue ->
                val level = (newValue as? Int) ?: 0
                preference.summary = panelBlurStrengthSummary(level)
                // The cached backdrop was rendered for the previous strength.
                PanelBlurHelper.releaseBitmap()
                true
            }

            updatePanelBlurPrefsEnabled()
        }

        /**
         * Dynamic colours: the background and the chrome follow the phone's wallpaper, and the
         * panels can follow the custom background picture instead.
         *
         * The panel-from-picture switch is only offered while a custom background is actually on,
         * because without a picture there is nothing to take a colour from.
         */
        private fun setupDynamicColorPreferences() {
            val dynamicSwitch =
                findPreference<SwitchPreferenceCompat>(AppConfig.PREF_DYNAMIC_COLORS_ENABLED)
            val fromBackgroundSwitch =
                findPreference<SwitchPreferenceCompat>(AppConfig.PREF_DYNAMIC_COLORS_FROM_BACKGROUND)

            dynamicSwitch?.setOnPreferenceChangeListener { _, _ ->
                // The palette is cached, so it has to be rebuilt for the new setting.
                DynamicColorHelper.invalidate()
                refreshDynamicColorStates()
                true
            }

            fromBackgroundSwitch?.setOnPreferenceChangeListener { _, _ ->
                DynamicColorHelper.invalidate()
                refreshDynamicColorStates()
                true
            }

            refreshDynamicColorStates()
        }

        /**
         * Keeps the dynamic-colour switches and their summaries in step with each other and with the
         * custom background, since the panel tint is only meaningful once a picture is set.
         */
        private fun refreshDynamicColorStates() {
            val dynamicOn =
                MmkvManager.decodeSettingsBool(AppConfig.PREF_DYNAMIC_COLORS_ENABLED, true)
            val bgOn = MmkvManager.decodeSettingsBool(AppConfig.PREF_CUSTOM_BACKGROUND_ENABLED, false)

            findPreference<SwitchPreferenceCompat>(AppConfig.PREF_DYNAMIC_COLORS_ENABLED)?.summary =
                if (dynamicOn) {
                    "Цвет фона и панелей берётся из обоев и темы телефона (Material You)"
                } else {
                    "Выключено — используется собственная палитра приложения"
                }

            findPreference<SwitchPreferenceCompat>(AppConfig.PREF_DYNAMIC_COLORS_FROM_BACKGROUND)?.apply {
                isEnabled = dynamicOn && bgOn
                summary = when {
                    !dynamicOn -> "Сначала включите динамические цвета выше"
                    !bgOn -> "Сначала включите кастомный фон выше"
                    else -> "Панели окрашиваются в цвет картинки; фон остаётся картинкой"
                }
            }
        }

        private fun setupCustomFontPreferences() {
            val fontPref = findPreference<ListPreference>(AppConfig.PREF_CUSTOM_FONT)
            val pickFontPref = findPreference<Preference>(AppConfig.PREF_CUSTOM_FONT_PICK)

            pickFontLauncher = registerForActivityResult(
                ActivityResultContracts.OpenDocument()
            ) { uri: Uri? ->
                if (uri == null) return@registerForActivityResult
                val path = AppFontHelper.importCustomFont(requireContext(), uri)
                if (path != null) {
                    val name = MmkvManager.decodeSettingsString(AppConfig.PREF_CUSTOM_FONT_NAME)
                    fontPref?.value = AppFontHelper.FONT_CUSTOM
                    updateFontSummaries()
                    requireContext().toast("Шрифт сохранён: ${name ?: "custom"}. Перезапустите приложение.")
                } else {
                    requireContext().toastError("Не удалось загрузить шрифт (.ttf / .otf)")
                }
            }

            pickFontPref?.setOnPreferenceClickListener {
                pickFontLauncher.launch(fontMimeTypes)
                true
            }

            fontPref?.setOnPreferenceChangeListener { _, newValue ->
                val key = newValue as? String ?: AppFontHelper.FONT_RUSSO_ONE
                if (key == AppFontHelper.FONT_CUSTOM) {
                    val path = MmkvManager.decodeSettingsString(AppConfig.PREF_CUSTOM_FONT_PATH)
                    if (path.isNullOrBlank()) {
                        pickFontLauncher.launch(fontMimeTypes)
                        return@setOnPreferenceChangeListener false
                    }
                }
                MmkvManager.encodeSettings(AppConfig.PREF_CUSTOM_FONT, key)
                AppFontHelper.invalidateCache()
                updateFontSummaries()
                requireContext().toast("Шрифт сохранён. Перезапустите приложение.")
                true
            }

            updateFontSummaries()
        }

        private fun updateFontSummaries() {
            val fontPref = findPreference<ListPreference>(AppConfig.PREF_CUSTOM_FONT)
            val pickFontPref = findPreference<Preference>(AppConfig.PREF_CUSTOM_FONT_PICK)
            val key = AppFontHelper.currentFontKey()
            val customName = MmkvManager.decodeSettingsString(AppConfig.PREF_CUSTOM_FONT_NAME)

            fontPref?.summary = AppFontHelper.displayName(key, customName)
            pickFontPref?.summary = if (!customName.isNullOrBlank()) {
                "Загружен: $customName\nТребуется перезапуск"
            } else {
                "Файл .ttf / .otf\nТребуется перезапуск"
            }
        }
    }

    fun onModeHelpClicked(view: View) {
        Utils.openUri(this, AppConfig.APP_WIKI_MODE)
    }
}
