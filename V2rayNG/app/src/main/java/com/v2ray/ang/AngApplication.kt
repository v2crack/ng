package com.v2ray.ang

import android.content.Context
import androidx.multidex.MultiDexApplication
import androidx.work.Configuration
import androidx.work.WorkManager
import com.tencent.mmkv.MMKV
import com.v2ray.ang.AppConfig.ANG_PACKAGE
import com.v2ray.ang.dto.SubscriptionItem
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import kotlinx.coroutines.*

class AngApplication : MultiDexApplication() {
companion object {
    lateinit var application: AngApplication
    private val subscriptionListeners = mutableListOf<SubscriptionUpdateListener>()

    fun addSubscriptionListener(listener: SubscriptionUpdateListener) {
        if (!subscriptionListeners.contains(listener)) {
            subscriptionListeners.add(listener)
        }
    }

    fun removeSubscriptionListener(listener: SubscriptionUpdateListener) {
        subscriptionListeners.remove(listener)
    }

    /**
     * Signals every registered listener that subscription data changed, so the open screen can
     * rebuild its groups and reload the profile list.
     */
    fun notifySubscriptionUpdated() {
        subscriptionListeners.forEach { it.onSubscriptionUpdated() }
    }
}

    override fun attachBaseContext(base: Context?) {
        super.attachBaseContext(base)
        application = this
    }

    private val workManagerConfiguration: Configuration = Configuration.Builder()
        .setDefaultProcessName("${ANG_PACKAGE}:bg")
        .build()

    override fun onCreate() {
        super.onCreate()

        MMKV.initialize(this)
        // Isolated latency workers need only shared MMKV and core initialization.
        // Do not run subscription creation, update checks or wallpaper work per probe process.
        val processName = if (android.os.Build.VERSION.SDK_INT >= 28) {
            android.app.Application.getProcessName()
        } else {
            try {
                java.io.File("/proc/self/cmdline").inputStream().use { input ->
                    input.readBytes().takeWhile { it != 0.toByte() }.toByteArray().toString(Charsets.UTF_8)
                }
            } catch (_: Exception) {
                null
            }
        }
        if (processName?.startsWith("$packageName:PingWorker") == true) return
        WorkManager.initialize(this, workManagerConfiguration)
        SettingsManager.initApp(this)
        SettingsManager.setNightMode()

        // Apply custom font app-wide (must be after MMKV so prefs are readable)
        com.v2ray.ang.util.AppFontHelper.applyAppWide(this)

        // Build the dynamic-colour palette up front: deriving it can read the wallpaper or decode
        // the custom background picture, and doing that on the main thread would stall the first
        // screen that asks for a colour.
        CoroutineScope(Dispatchers.IO).launch {
            com.v2ray.ang.util.DynamicColorHelper.prewarm(applicationContext)
        }

        es.dmoral.toasty.Toasty.Config.getInstance()
            .setGravity(android.view.Gravity.BOTTOM, 0, 300)
            .apply()
        createPermanentGroup()
        migrateByeDpiIndex()
    }

    /**
     * Moves the stored ByeDPI position into the same space the tabs use.
     *
     * The value used to be a row number in the settings list, which also listed the empty
     * "Default" group that has no tab. That made a page placed second in the list appear third
     * among the tabs. The list no longer shows that row, so the old value has to lose the hidden
     * rows that preceded it - exactly once, which the flag guarantees.
     */
    private fun migrateByeDpiIndex() {
        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_BYEDPI_INDEX_V2, false)) return
        val stored = MmkvManager.decodeSettingsInt(AppConfig.PREF_BYEDPI_PAGE_INDEX, Int.MAX_VALUE)
        if (stored != Int.MAX_VALUE && stored > 0) {
            val subscriptions = MmkvManager.decodeSubscriptions()
            val before = subscriptions.take(stored.coerceIn(0, subscriptions.size))
            val hidden = before.count {
                it.guid == AppConfig.DEFAULT_SUBSCRIPTION_ID &&
                    MmkvManager.decodeServerList(it.guid).isEmpty()
            }
            if (hidden > 0) {
                MmkvManager.encodeSettings(
                    AppConfig.PREF_BYEDPI_PAGE_INDEX,
                    (stored - hidden).coerceAtLeast(0)
                )
            }
        }
        MmkvManager.encodeSettings(AppConfig.PREF_BYEDPI_INDEX_V2, true)
    }

private fun createPermanentGroup() {
    // Restore the original HTTP Community subscription. Remove only the two
    // superseded built-in channel IDs, never user-created subscriptions by name.
    val subscriptions = MmkvManager.decodeSubscriptions()
    listOf("permanent_community", "permanent_bypass").forEach { id ->
        if (subscriptions.any { it.guid == id }) MmkvManager.removeSubscription(id)
    }
    createOnePermanentGroup("permanent_junify", "subs", "✨ 𝘾𝙤𝙢𝙢𝙪𝙣𝙞𝙩𝙮 ✨")
}

private fun createOnePermanentGroup(groupId: String, channel: String, remarks: String) {
    val permanentUrl = "https://junify.fun/$channel"
    val subs = MmkvManager.decodeSubscriptions()

    val existing = subs.firstOrNull { it.guid == groupId }
    if (existing != null) {
        // Migrate URL / remarks / flag if anything changed
        if (existing.subscription.url != permanentUrl
            || !existing.subscription.isPermanent
            || existing.subscription.remarks != remarks
        ) {
            existing.subscription.url = permanentUrl
            existing.subscription.isPermanent = true
            existing.subscription.remarks = remarks
            MmkvManager.encodeSubscription(groupId, existing.subscription)
        }
        return
    }

    val group = SubscriptionItem(
        remarks = remarks,
        url = permanentUrl,
        enabled = true,
        autoUpdate = true,
        updateInterval = 360,
        isPermanent = true
    )
    MmkvManager.encodeSubscription(groupId, group)

    CoroutineScope(Dispatchers.IO).launch {
        try {
            android.util.Log.d("AngApplication", "Auto-updating $channel subscription after creation")
            val result = com.v2ray.ang.handler.AngConfigManager.updateConfigViaSub(
                com.v2ray.ang.dto.SubscriptionCache(groupId, group)
            )
            withContext(Dispatchers.Main) {
                android.util.Log.d("AngApplication", "$channel updated: ${result.configCount} configs")
                notifySubscriptionUpdated()
            }
        } catch (e: Exception) {
            android.util.Log.e("AngApplication", "Failed to auto-update $channel", e)
        }
    }
}
}
