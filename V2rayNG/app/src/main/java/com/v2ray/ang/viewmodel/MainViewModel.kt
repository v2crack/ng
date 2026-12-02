package com.v2ray.ang.viewmodel

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.AssetManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.AngApplication
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.dto.GroupMapItem
import com.v2ray.ang.dto.ServersCache
import com.v2ray.ang.dto.SubscriptionCache
import com.v2ray.ang.dto.SubscriptionUpdateResult
import com.v2ray.ang.dto.TestServiceMessage
import com.v2ray.ang.dto.TestServiceEvent
import com.v2ray.ang.enums.EConfigType
import java.util.UUID
import com.v2ray.ang.extension.matchesPattern
import com.v2ray.ang.extension.serializable
import com.v2ray.ang.extension.toast
import com.v2ray.ang.extension.toastError
import com.v2ray.ang.extension.toastSuccess
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.handler.GeoManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.SpeedtestManager
import com.v2ray.ang.handler.WhoisManager
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.MessageUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.regex.PatternSyntaxException

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private var serverList = mutableListOf<String>() // MmkvManager.decodeServerList()
    var subscriptionId: String = MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID, "").orEmpty()
    var keywordFilter = ""
    val serversCache = mutableListOf<ServersCache>()

    /**
     * Last generated share link per profile. Searching inside links must not rebuild every URI on
     * every keystroke; the profile hash makes the cache self-invalidating when the profile changes.
     */
    private val shareLinkCache = HashMap<String, Pair<Int, String>>()
    val isRunning by lazy { MutableLiveData<Boolean>() }
    // Null means no operation is pending; true means stopping, false means starting.
    val connectionTransition = MutableLiveData<Boolean?>(null)
    val connectionTimeout = MutableLiveData<Boolean?>(null)
    // Null denotes Xray (or no running service); ByeDPI identifies itself in broadcasts.
    var runningEngine: String? = null
        private set
    private var transitionJob: Job? = null
    private var listening = false

    fun beginConnectionTransition(stopping: Boolean) {
        transitionJob?.cancel()
        connectionTimeout.value = null
        connectionTransition.value = stopping
        transitionJob = viewModelScope.launch {
            delay(12_000L) // Longer than the daemon's eight-second stop watchdog.
            connectionTransition.value = null
            connectionTimeout.value = stopping
        }
    }

    fun finishConnectionTransition() {
        transitionJob?.cancel()
        transitionJob = null
        connectionTransition.value = null
        connectionTimeout.value = null
    }
    val updateListAction by lazy { MutableLiveData<Int>() }
    val updateGeoAction by lazy { MutableLiveData<Int>() }
    val updateGeoDoneAction by lazy { MutableLiveData<Pair<Int, Int>>() }
    /**
     * What the bottom bar should show, and what it means.
     *
     * The outcome is carried explicitly instead of being inferred from the text: the wording is
     * translated, so matching on "Пинг" would break in every other locale.
     */
    enum class TestStatus { Progress, Success, Failure }

    data class TestMessage(val text: String, val status: TestStatus)

    val updateTestResultAction by lazy { MutableLiveData<TestMessage>() }

    /** The batch started by [testAllProfilesTcping], so a second launch can cancel the first. */
    private var startupPingJob: Job? = null
    val isTestingRealPing = MutableLiveData(false)
    var realPingRemaining = 0
        private set
    val realPingTotal: Int get() = realPingGuids.size
    private var realPingRequestId: String? = null
    private var realPingGuids: Set<String> = emptySet()
    private var realPingResults = mutableSetOf<String>()

    /** Guards [runStartupAutomation] so a rotation does not repeat the startup work. */
    private var startupAutomationStarted = false

    /**
     * Refer to the official documentation for [registerReceiver](https://developer.android.com/reference/androidx/core/content/ContextCompat#registerReceiver(android.content.Context,android.content.BroadcastReceiver,android.content.IntentFilter,int):
     * `registerReceiver(Context, BroadcastReceiver, IntentFilter, int)`.
     */
    fun startListenBroadcast() {
        if (listening) return
        listening = true
        if (isRunning.value == null) isRunning.value = false
        val mFilter = IntentFilter(AppConfig.BROADCAST_ACTION_ACTIVITY)
        ContextCompat.registerReceiver(getApplication(), mMsgReceiver, mFilter, Utils.receiverFlags())
        MessageUtil.sendMsg2Service(getApplication(), AppConfig.MSG_REGISTER_CLIENT, "")
    }

    /**
     * Called when the ViewModel is cleared.
     */
    override fun onCleared() {
        if (listening) getApplication<AngApplication>().unregisterReceiver(mMsgReceiver)
        transitionJob?.cancel()
        cancelRealPing()
        startupPingJob?.cancel()
        SpeedtestManager.closeAllTcpSockets()
        LogUtil.i(AppConfig.TAG, "Main ViewModel is cleared")
        super.onCleared()
    }

    /**
     * Reloads the server list based on current subscription filter.
     */
    fun reloadServerList() {
        serverList = if (subscriptionId.isEmpty()) {
            MmkvManager.decodeAllServerList()
        } else {
            MmkvManager.decodeServerList(subscriptionId)
        }

        updateCache()
        applyPinnedOrder()
        updateListAction.value = -1
    }

    /**
     * Moves pinned profiles to the top, in the order they were pinned
     * (most recently pinned first). Non-pinned keep their original order.
     */
    fun applyPinnedOrder() {
        val pinned = MmkvManager.decodePinnedConfigs()
        if (pinned.isEmpty()) return
        val idxMap = pinned.withIndex().associate { it.value to it.index }
        serversCache.sortBy { sc ->
            val fp = try { MmkvManager.profileFingerprint(sc.guid) } catch (e: Exception) { "" }
            idxMap[fp] ?: Int.MAX_VALUE
        }
    }

    /**
     * Toggles the pinned (liked) state of a server and reloads the list.
     */
    fun pinServer(guid: String) {
        val fp = MmkvManager.profileFingerprint(guid)
        if (MmkvManager.isPinnedConfig(fp)) {
            MmkvManager.removePinnedConfig(fp)
        } else {
            MmkvManager.addPinnedConfig(fp)
        }
        reloadServerList()
    }

    /**
     * Checks whether a server is currently pinned (liked).
     */
    fun isPinned(guid: String): Boolean {
        return try {
            MmkvManager.isPinnedConfig(MmkvManager.profileFingerprint(guid))
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Removes a server by its GUID.
     * @param guid The GUID of the server to remove.
     */
    fun removeServer(guid: String) {
        serverList.remove(guid)
        MmkvManager.removeServer(guid)
        val index = getPosition(guid)
        if (index >= 0) {
            serversCache.removeAt(index)
        }
    }

    /**
     * Swaps the positions of two servers.
     * @param fromPosition The initial position of the server.
     * @param toPosition The target position of the server.
     */
    fun swapServer(fromPosition: Int, toPosition: Int) {
        if (subscriptionId.isEmpty()) {
            return
        }

        Collections.swap(serverList, fromPosition, toPosition)
        Collections.swap(serversCache, fromPosition, toPosition)

        MmkvManager.encodeServerList(serverList, subscriptionId)
    }

    /**
     * Updates the cache of servers.
     */
    @Synchronized
    fun updateCache() {
        serversCache.clear()
        val kw = keywordFilter.trim()
        val searchRegex = try {
            if (kw.isNotEmpty()) Regex(kw, setOf(RegexOption.IGNORE_CASE)) else null
        } catch (e: PatternSyntaxException) {
            null // Fallback to literal search if regex is invalid
        }
        for (guid in serverList) {
            val profile = MmkvManager.decodeServerConfig(guid) ?: continue
            if (kw.isEmpty()) {
                serversCache.add(ServersCache(guid, profile))
                continue
            }

            val remarks = profile.remarks
            val description = profile.description.orEmpty()
            val server = profile.server.orEmpty()
            val protocol = profile.configType.name
            // Link-relevant fields, so a bare "xhttp", "reality" or "grpc" also matches, without
            // having to render the whole share URI first.
            val linkFields = listOf(
                profile.network, profile.headerType, profile.host, profile.path,
                profile.mode, profile.serviceName, profile.authority, profile.xhttpMode,
                profile.security, profile.sni, profile.alpn, profile.fingerPrint,
                profile.flow, profile.method, profile.username, profile.publicKey,
                profile.shortId, profile.obfsPassword, profile.xhttpExtra, profile.finalMask
            ).joinToString("\u0001") { it.orEmpty() }
            if (remarks.matchesPattern(searchRegex, kw)
                || description.matchesPattern(searchRegex, kw)
                || server.matchesPattern(searchRegex, kw)
                || protocol.matchesPattern(searchRegex, kw)
                || linkFields.matchesPattern(searchRegex, kw)
            ) {
                serversCache.add(ServersCache(guid, profile))
                continue
            }

            // Full share link content: typing e.g. "type=xhttp" finds every config whose link
            // carries that parameter. Links are only generated for terms that look like a link
            // parameter - a plain word cannot appear in a share link unless it is already in the
            // remarks/server fields checked above, and building every URI on each keystroke is
            // noticeably expensive on large subscriptions.
            if (kw.contains('=') || kw.contains("://")) {
                val shareUrl = try {
                    val hash = profile.hashCode()
                    val cached = shareLinkCache[guid]
                    if (cached != null && cached.first == hash) {
                        cached.second
                    } else {
                        AngConfigManager.shareConfig(guid).also { shareLinkCache[guid] = hash to it }
                    }
                } catch (e: Exception) {
                    ""
                }
                if (shareUrl.isNotEmpty() && shareUrl.matchesPattern(searchRegex, kw)) {
                    serversCache.add(ServersCache(guid, profile))
                    continue
                }
            }

            // Cached whois answers: only profiles that were looked up before are searched.
            val whoisServer = profile.server
            if (!whoisServer.isNullOrBlank()) {
                val whoisText = try {
                    WhoisManager.getCached(whoisServer)?.text.orEmpty()
                } catch (e: Exception) {
                    ""
                }
                if (whoisText.isNotEmpty() && whoisText.matchesPattern(searchRegex, kw)) {
                    serversCache.add(ServersCache(guid, profile))
                }
            }
        }
    }

    /**
     * Updates the configuration via subscription for all servers.
     * @return Detailed result of the subscription update operation.
     */
    fun updateConfigViaSubAll(cancellation: com.v2ray.ang.handler.SubscriptionUpdateCancellation? = null): SubscriptionUpdateResult {
        if (subscriptionId.isEmpty()) {
            return AngConfigManager.updateConfigViaSubAll(cancellation)
        } else {
            val subItem = MmkvManager.decodeSubscription(subscriptionId) ?: return SubscriptionUpdateResult()
            return AngConfigManager.updateConfigViaSub(SubscriptionCache(subscriptionId, subItem), cancellation)
        }
    }

    /**
     * Exports all servers.
     * @return The number of exported servers.
     */
    fun exportAllServer(): Int {
        val serverListCopy =
            if (subscriptionId.isEmpty() && keywordFilter.isEmpty()) {
                serverList
            } else {
                serversCache.map { it.guid }.toList()
            }

        val ret = AngConfigManager.shareNonCustomConfigsToClipboard(
            getApplication<AngApplication>(),
            serverListCopy
        )
        return ret
    }

    /**
     * Tests the TCP ping for all servers.
     */
    fun testAllTcping() {
        startTcpBatch(serversCache.map { it.guid })
    }

    /**
     * Pings every profile of every subscription — the "Пинг при запуске" advanced setting.
     *
     * This is the TCP probe rather than the real ping: a real ping starts a V2Ray core per profile
     * and that core aborts natively while the tunnel is down, and when the app is opened the tunnel
     * is normally down. The TCP probe only opens a socket, so it works with the service stopped.
     *
     * @return The number of profiles queued for testing.
     */
    fun testAllProfilesTcping(): Int = startTcpBatch(MmkvManager.decodeAllServerList())

    private fun startTcpBatch(targets: List<String>): Int {
        cancelRealPing()
        val previous = startupPingJob
        previous?.cancel()
        SpeedtestManager.closeAllTcpSockets()
        val guids = targets.distinct().filterNot {
            AngConfigManager.isAmneziaGatewayProfile(MmkvManager.decodeServerConfig(it))
        }
        MmkvManager.clearAllTestDelayResults(guids)
        updateListAction.value = -1
        val permits = SettingsManager.getPingThreads().coerceIn(1, 16)
        startupPingJob = viewModelScope.launch(Dispatchers.IO) {
            previous?.join()
            val next = AtomicInteger(0)
            coroutineScope {
                repeat(minOf(permits, guids.size)) {
                    launch {
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val index = next.getAndIncrement()
                            if (index >= guids.size) break
                            val guid = guids[index]
                            val result = try {
                                val profile = MmkvManager.decodeServerConfig(guid)
                                // CUSTOM chain profiles can have an unreachable
                                // first outbound and a reachable dialer relay.
                                val candidates = mutableListOf<Pair<String, Int>>()
                                if (profile != null) {
                                    profile.pingServer?.takeIf { it.isNotBlank() }?.let { host ->
                                        profile.pingPort?.toIntOrNull()?.takeIf { it in 1..65535 }
                                            ?.let { candidates += host to it }
                                    }
                                    profile.pingCandidates?.forEach { endpoint ->
                                        val idx = endpoint.lastIndexOf(':')
                                        if (idx > 0) {
                                            val host = endpoint.substring(0, idx)
                                            val port = endpoint.substring(idx + 1).toIntOrNull()
                                            if (port != null && port in 1..65535) candidates += host to port
                                        }
                                    }
                                    profile.server?.takeIf { it.isNotBlank() }?.let { host ->
                                        profile.serverPort?.toIntOrNull()?.takeIf { it in 1..65535 }
                                            ?.let { candidates += host to it }
                                    }
                                }
                                var result = -1L
                                for ((host, port) in candidates.distinct()) {
                                    result = SpeedtestManager.tcping(host, port)
                                    if (result >= 0) break
                                }
                                result
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) { -1L }
                            currentCoroutineContext().ensureActive()
                            withContext(Dispatchers.Main) {
                                if (MmkvManager.decodeServerConfig(guid) != null) {
                                    MmkvManager.encodeServerTestDelayMillis(guid, if (result >= 0) result.coerceAtLeast(1) else -1L)
                                    val position = getPosition(guid)
                                    if (position >= 0) updateListAction.value = position
                                }
                            }
                        }
                    }
                }
            }
            withContext(Dispatchers.Main) { updateListAction.value = -1 }
        }
        return guids.size
    }

    /**
     * Runs the "on startup" advanced settings once per app launch: refresh every subscription
     * ("Автообновление при запуске") and then ping every profile ("Пинг при запуске").
     *
     * The refresh goes first on purpose — pinging profiles that the refresh is about to replace
     * would measure stale servers. Pinging afterwards also covers the profiles the refresh just
     * pulled in, which is the useful order for the user.
     *
     * Called from the main screen; [startupAutomationStarted] keeps a configuration change
     * (rotation) from repeating the whole batch.
     */
    fun runStartupAutomation() {
        if (startupAutomationStarted) {
            return
        }
        val updateSubs = MmkvManager.decodeSettingsBool(AppConfig.PREF_UPDATE_SUB_ON_STARTUP, false)
        val pingAll = MmkvManager.decodeSettingsBool(AppConfig.PREF_PING_ON_STARTUP, false)
        if (!updateSubs && !pingAll) {
            return
        }
        startupAutomationStarted = true

        viewModelScope.launch {
            val context = getApplication<AngApplication>()
            if (updateSubs) {
                val result = withContext(Dispatchers.IO) {
                    AngConfigManager.updateConfigViaSubAll()
                }
                if (result.configCount > 0) {
                    withContext(Dispatchers.Main) {
                        // Rebuild the group tabs as well: a refresh can add or rename groups.
                        AngApplication.notifySubscriptionUpdated()
                        context.toast(
                            context.getString(R.string.title_update_config_count, result.configCount)
                        )
                    }
                }
            }

            if (pingAll) {
                // The per-row results are the live feedback; this only reports the batch size.
                val count = testAllProfilesTcping()
                if (count > 0) {
                    context.toast(context.getString(R.string.connection_test_testing_count, count))
                }
            }
        }
    }

    /**
     * Tests the real ping for all servers.
     */
    fun testAllRealPing() {
        startupPingJob?.cancel()
        SpeedtestManager.closeAllTcpSockets()
        // Capture the exact visible target set on Main; never read mutable UI caches from a worker.
        val guids = serversCache.map { it.guid }.distinct().filterNot {
            AngConfigManager.isAmneziaGatewayProfile(MmkvManager.decodeServerConfig(it))
        }
        if (guids.isEmpty()) {
            cancelRealPing()
            return
        }
        val requestId = UUID.randomUUID().toString()
        realPingRequestId = requestId
        realPingGuids = guids.toSet()
        realPingRemaining = guids.size
        isTestingRealPing.value = true
        realPingResults = mutableSetOf()
        MmkvManager.clearAllTestDelayResults(guids)
        updateListAction.value = -1
        val started = MessageUtil.sendMsg2TestService(
            getApplication(),
            TestServiceMessage(
                key = AppConfig.MSG_MEASURE_CONFIG,
                serverGuids = guids,
                requestId = requestId
            )
        )
        if (!started) {
            realPingRequestId = null
            isTestingRealPing.value = false
            realPingGuids = emptySet()
            updateTestResultAction.value = TestMessage(
                getApplication<AngApplication>().getString(R.string.toast_services_failure),
                TestStatus.Failure
            )
        }
    }

    fun cancelRealPing() {
        if (realPingRequestId == null) return
        realPingRequestId = null
        isTestingRealPing.value = false
        updateTestResultAction.value = TestMessage(
            getApplication<AngApplication>().getString(android.R.string.cancel),
            TestStatus.Progress
        )
        realPingGuids = emptySet()
        realPingResults.clear()
        MessageUtil.sendMsg2TestService(getApplication(),
            TestServiceMessage(key = AppConfig.MSG_MEASURE_CONFIG_CANCEL))
    }

    /**
     * Tests the real ping for the current server.
     */
    fun testCurrentServerRealPing() {
        MessageUtil.sendMsg2Service(getApplication(), AppConfig.MSG_MEASURE_DELAY, "")
    }

    /**
     * "Проверить локации": resolves the country of every profile in the current group through the
     * configured geo API and caches the code, which the rows show as flag + code left of the ping.
     *
     * @return the number of profiles queued for the lookup
     */
    fun checkAllLocations(): Int {
        val guids = serverList.toList()
        if (guids.isEmpty()) return 0

        viewModelScope.launch(Dispatchers.IO) {
            val items = guids.mapNotNull { guid ->
                MmkvManager.decodeServerConfig(guid)?.let { ServersCache(guid, it) }
            }.filter { !it.profile.server.isNullOrBlank() }
            if (items.isEmpty()) {
                withContext(Dispatchers.Main) { updateGeoDoneAction.value = 0 to 0 }
                return@launch
            }

            val permits = SettingsManager.getPingThreads().coerceAtLeast(1)
            val gate = Semaphore(permits)
            var ok = 0
            var failed = 0
            val lock = Any()
            items.map { item ->
                launch {
                    gate.withPermit {
                        val code = try {
                            GeoManager.lookupCountryCode(
                                item.profile.server,
                                allowBuiltinFallback = true
                            )
                        } catch (e: Exception) {
                            LogUtil.e(AppConfig.TAG, "Geo lookup failed for ${item.profile.server}", e)
                            null
                        }
                        MmkvManager.encodeGeoCode(item.guid, code)
                        synchronized(lock) {
                            if (code == null) failed++ else ok++
                        }
                        withContext(Dispatchers.Main) {
                            updateGeoAction.value = getPosition(item.guid)
                        }
                    }
                }
            }.joinAll()
            withContext(Dispatchers.Main) {
                updateGeoDoneAction.value = ok to failed
            }
        }
        return guids.size
    }

    /**
     * Резолв IP: resolves every profile's domain in the current group to an IP and writes the
     * address back into the profile. Profiles already pointing at an IP are left alone.
     *
     * @return the number of profiles whose address was replaced
     */
    suspend fun resolveAllServerIps(): Int {
        return withContext(Dispatchers.IO) {
            var count = 0
            val guids = serverList.toList()
            for (guid in guids) {
                val item = MmkvManager.decodeServerConfig(guid) ?: continue
                val server = item.server?.trim().orEmpty()
                if (server.isEmpty() || Utils.isPureIpAddress(server)) continue
                val ips = HttpUtil.resolveHostToIP(
                    server,
                    MmkvManager.decodeSettingsBool(AppConfig.PREF_PREFER_IPV6)
                )
                val ip = ips?.firstOrNull() ?: continue
                item.server = ip
                item.description = AngConfigManager.generateDescription(item)
                MmkvManager.encodeServerConfig(guid, item)
                count++
            }
            count
        }
    }

    /**
     * Мульти-whois: whois for every profile in the current group's address, results are cached.
     *
     * @return the list of (guid, remarks, result) entries that were looked up
     */
    suspend fun whoisAll(): List<Triple<String, String, WhoisManager.WhoisResult>> {
        return withContext(Dispatchers.IO) {
            val permits = SettingsManager.getPingThreads().coerceAtLeast(1)
            val gate = Semaphore(permits)
            val results = mutableListOf<Triple<String, String, WhoisManager.WhoisResult>>()
            val lock = Any()
            val items = serverList.toList().mapNotNull { guid ->
                MmkvManager.decodeServerConfig(guid)?.let { ServersCache(guid, it) }
            }.filter { !it.profile.server.isNullOrBlank() }
            items.map { item ->
                launch {
                    gate.withPermit {
                        val result = try {
                            WhoisManager.whois(item.profile.server.orEmpty())
                        } catch (e: Exception) {
                            LogUtil.e(AppConfig.TAG, "Whois failed for ${item.profile.server}", e)
                            null
                        } ?: return@withPermit
                        synchronized(lock) {
                            results.add(Triple(item.guid, item.profile.remarks, result))
                        }
                    }
                }
            }.joinAll()
            results
        }
    }

    /**
     * Changes the subscription ID.
     * @param id The new subscription ID.
     */
    fun subscriptionIdChanged(id: String) {
        if (subscriptionId != id) {
            subscriptionId = id
            MmkvManager.encodeSettings(AppConfig.CACHE_SUBSCRIPTION_ID, subscriptionId)
        }
        reloadServerList()
    }

    /**
     * Applies the user's "start on this subscription" choice.
     *
     * Called once when the main screen is created. An empty preference means "reopen whatever was
     * last used", which is why nothing happens in that case - [subscriptionId] was already
     * initialised from [AppConfig.CACHE_SUBSCRIPTION_ID].
     *
     * If the chosen subscription no longer exists (it was deleted, or a refresh dropped it) the
     * preference is cleared so the app does not keep pointing at a group that cannot be shown.
     */
    fun applyDefaultSubscription() {
        val preferred = MmkvManager
            .decodeSettingsString(AppConfig.PREF_DEFAULT_SUBSCRIPTION_ID)
            .orEmpty()
        if (preferred.isEmpty()) return
        // The ByeDPI page is selected by the pager, not by a subscription id, so there is nothing
        // to resolve here - and the marker must not be cleared as an unknown subscription.
        if (preferred == AppConfig.PREF_VALUE_BYEDPI) return

        val exists = MmkvManager.decodeSubscriptions().any { it.guid == preferred }
        if (!exists) {
            MmkvManager.encodeSettings(AppConfig.PREF_DEFAULT_SUBSCRIPTION_ID, "")
            return
        }
        subscriptionIdChanged(preferred)
    }

    /**
     * Gets the subscriptions.
     * @param context The context.
     * @return A pair of lists containing the subscription IDs and remarks.
     */
    fun getSubscriptions(context: Context): List<GroupMapItem> {
        val subscriptions = MmkvManager.decodeSubscriptions()
        if (subscriptionId.isNotEmpty()
            && !subscriptions.map { it.guid }.contains(subscriptionId)
        ) {
            subscriptionIdChanged("")
        }

        val groups = mutableListOf<GroupMapItem>()
        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_GROUP_ALL_DISPLAY)) {
            groups.add(
                GroupMapItem(
                    id = "",
                    remarks = context.getString(R.string.filter_config_all),
                    isPermanent = false
                )
            )
        }
        subscriptions.forEach { sub ->
            // The "Default" group is not a subscription the user asked for: it is where profiles
            // that belong to no subscription are kept. It is worth a tab only while such a profile
            // exists, so an empty one is hidden instead of leaving a permanent blank page.
            if (sub.guid == AppConfig.DEFAULT_SUBSCRIPTION_ID &&
                MmkvManager.decodeServerList(sub.guid).isEmpty()
            ) {
                return@forEach
            }
            groups.add(
                GroupMapItem(
                    id = sub.guid,
                    remarks = sub.subscription.remarks,
                    isPermanent = sub.subscription.isPermanent
                )
            )
        }
        return groups
    }

    /**
     * Gets the position of a server by its GUID.
     * @param guid The GUID of the server.
     * @return The position of the server.
     */
    fun getPosition(guid: String): Int {
        serversCache.forEachIndexed { index, it ->
            if (it.guid == guid)
                return index
        }
        return -1
    }

    /** Number of profiles in the current group (independent of the search filter). */
    fun profileCount(): Int = serverList.size

    /**
     * Removes duplicate servers.
     * @return The number of removed servers.
     */
    fun removeDuplicateServer(): Int {
        val serversCacheCopy = serversCache.toList().toMutableList()
        val deleteServer = mutableListOf<String>()
        serversCacheCopy.forEachIndexed { index, sc ->
            val profile = sc.profile
            serversCacheCopy.forEachIndexed { index2, sc2 ->
                if (index2 > index) {
                    val profile2 = sc2.profile
                    if (profile == profile2 && !deleteServer.contains(sc2.guid)) {
                        deleteServer.add(sc2.guid)
                    }
                }
            }
        }
        for (it in deleteServer) {
            MmkvManager.removeServer(it)
        }

        return deleteServer.count()
    }

    /**
     * Removes all servers.
     * @return The number of removed servers.
     */
    fun removeAllServer(): Int {
        val count =
            if (subscriptionId.isEmpty() && keywordFilter.isEmpty()) {
                MmkvManager.removeAllServer()
            } else {
                val serversCopy = serversCache.toList()
                for (item in serversCopy) {
                    MmkvManager.removeServer(item.guid)
                }
                serversCache.toList().count()
            }
        return count
    }

    /**
     * Removes invalid servers.
     * @return The number of removed servers.
     */
    fun removeInvalidServer(): Int {
        var count = 0
        if (subscriptionId.isEmpty() && keywordFilter.isEmpty()) {
            count += MmkvManager.removeInvalidServer("")
        } else {
            val serversCopy = serversCache.toList()
            for (item in serversCopy) {
                count += MmkvManager.removeInvalidServer(item.guid)
            }
        }
        return count
    }

    /**
     * Sorts servers by their test results.
     */
    fun sortByTestResults() {
        if (subscriptionId.isEmpty()) {
            MmkvManager.decodeSubsList().forEach { guid ->
                sortByTestResultsForSub(guid)
            }
        } else {
            sortByTestResultsForSub(subscriptionId)
        }
    }

    /**
     * Sorts servers by their test results for a specific subscription.
     * @param subId The subscription ID to sort servers for.
     */
    private fun sortByTestResultsForSub(subId: String) {
        data class ServerDelay(var guid: String, var testDelayMillis: Long)

        val serverDelays = mutableListOf<ServerDelay>()
        val serverListToSort = MmkvManager.decodeServerList(subId)

        serverListToSort.forEach { key ->
            val delay = MmkvManager.decodeServerAffiliationInfo(key)?.testDelayMillis ?: 0L
            serverDelays.add(ServerDelay(key, if (delay <= 0L) 999999 else delay))
        }
        serverDelays.sortBy { it.testDelayMillis }

        val sortedServerList = serverDelays.map { it.guid }.toMutableList()

        // Save the sorted list for this subscription
        MmkvManager.encodeServerList(sortedServerList, subId)
    }


    /**
     * Initializes assets.
     * @param assets The asset manager.
     */
    fun initAssets(assets: AssetManager) {
        viewModelScope.launch(Dispatchers.Default) {
            SettingsManager.initAssets(getApplication<AngApplication>(), assets)
        }
    }

    /**
     * Filters the configuration by a keyword.
     * @param keyword The keyword to filter by.
     */
    fun filterConfig(keyword: String) {
        if (keyword == keywordFilter) {
            return
        }
        keywordFilter = keyword
        reloadServerList()
    }
/**
 * Formats all server profiles by adding country emoji based on IP address
 * @return Number of formatted profiles
 */
suspend fun formatAllProfilesWithEmoji(): Int {
    return withContext(Dispatchers.IO) {
        var count = 0
        val serversToUpdate = serversCache.toList()
        
        for (serverCache in serversToUpdate) {
            val profile = serverCache.profile
            val oldRemark = profile.remarks
            
            // Skip if already has flag emoji at start
            if (oldRemark.matches(Regex("^[\\uD83C][\\uDDE6-\\uDDFF][\\uD83C][\\uDDE6-\\uDDFF].*"))) {
                continue
            }
            
            // Get server address directly from ProfileItem
            val serverAddress = profile.server
            
            if (serverAddress.isNullOrBlank()) {
                continue
            }
            
            // Get country code from API
            val countryCode = try {
                SpeedtestManager.getServerCountryInfo(serverAddress)
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to get country for $serverAddress", e)
                null
            }
            
            // Only add emoji if we got a country code
            if (!countryCode.isNullOrBlank()) {
                val emoji = Utils.countryCodeToEmoji(countryCode)
                val newRemark = "$emoji $oldRemark"
                if (newRemark != oldRemark) {
                    profile.remarks = newRemark
                    MmkvManager.encodeServerConfig(serverCache.guid, profile)
                    count++
                }
            }
        }
        
        count
    }
}

    fun findSubscriptionIdBySelect(): String? {
        // Get the selected server GUID
        val selectedGuid = MmkvManager.getSelectServer()
        if (selectedGuid.isNullOrEmpty()) {
            return null
        }

        val config = MmkvManager.decodeServerConfig(selectedGuid)
        return config?.subscriptionId
    }

    private fun onTestsFinished(testedGuids: Set<String>) {
        // A negative HTTP probe can mean a blocked test URL, transport error, or
        // native setup problem. It is not sufficient evidence to delete user profiles.
        // Keep automatic sorting, but do not auto-remove on a latency failure.
        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_AUTO_SORT_AFTER_TEST)) {
            testedGuids.mapNotNull { MmkvManager.decodeServerConfig(it)?.subscriptionId }
                .distinct().forEach { sortByTestResultsForSub(it) }
        }
        reloadServerList()
    }

    private val mMsgReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.getIntExtra("key", 0)) {
                AppConfig.MSG_STATE_RUNNING -> {
                    runningEngine = intent.getStringExtra("content").takeIf { it == "byedpi" }
                    isRunning.value = true
                }

                AppConfig.MSG_STATE_NOT_RUNNING -> {
                    // A core status reply is not evidence that the VPN TUN has closed.
                    if (connectionTransition.value != true && connectionTimeout.value != true) {
                        isRunning.value = false
                    }
                }

AppConfig.MSG_STATE_START_SUCCESS -> {
    getApplication<AngApplication>().toastSuccess(R.string.toast_services_success)
    runningEngine = intent.getStringExtra("content").takeIf { it == "byedpi" }
    isRunning.value = true
    if (connectionTransition.value == false) finishConnectionTransition()

    if (runningEngine != "byedpi" && MmkvManager.decodeSettingsBool(AppConfig.PREF_AUTO_PING_AFTER_START, false)) {
        updateTestResultAction.value = TestMessage(
            getApplication<AngApplication>().getString(R.string.connection_test_testing),
            TestStatus.Progress
        )
        testCurrentServerRealPing()
    }
}

                AppConfig.MSG_STATE_START_FAILURE -> {
                    getApplication<AngApplication>().toastError(R.string.toast_services_failure)
                    // A failure during stop is not proof that the VPN is gone.
                    if (connectionTransition.value != true && connectionTimeout.value != true) {
                        isRunning.value = false
                        if (connectionTransition.value == false) finishConnectionTransition()
                    }
                }

                AppConfig.MSG_STATE_STOP_SUCCESS -> {
                    runningEngine = null
                    isRunning.value = false
                    if (connectionTransition.value == true || connectionTimeout.value == true) finishConnectionTransition()
                }

                // Two branches on purpose: each states its own outcome, and matching a non-null
                // constant is also what tells the compiler `intent` is not null here.
                AppConfig.MSG_MEASURE_DELAY_SUCCESS -> {
                    updateTestResultAction.value = TestMessage(
                        intent.getStringExtra("content").orEmpty(),
                        TestStatus.Success
                    )
                }

                AppConfig.MSG_MEASURE_DELAY_FAILURE -> {
                    updateTestResultAction.value = TestMessage(
                        intent.getStringExtra("content").orEmpty(),
                        TestStatus.Failure
                    )
                }

                AppConfig.MSG_MEASURE_CONFIG_SUCCESS -> {
                    val event = intent.serializable<TestServiceEvent>("content") ?: return
                    if (event.requestId != realPingRequestId || event.guid !in realPingGuids) return
                    realPingResults.add(event.guid)
                    if (MmkvManager.decodeServerConfig(event.guid) == null) return
                    MmkvManager.encodeServerTestDelayMillis(event.guid, event.delay)
                    val position = getPosition(event.guid)
                    if (position >= 0) updateListAction.value = position
                }

                AppConfig.MSG_MEASURE_CONFIG_NOTIFY -> {
                    val event = intent.serializable<TestServiceEvent>("content") ?: return
                    if (event.requestId != realPingRequestId) return
                    realPingRemaining = event.remaining.coerceIn(0, realPingTotal)
                    updateTestResultAction.value = TestMessage(
                        getApplication<AngApplication>()
                            .getString(R.string.connection_runing_task_left, event.remaining.toString()),
                        TestStatus.Progress
                    )
                }

                AppConfig.MSG_MEASURE_CONFIG_FINISH -> {
                    val event = intent.serializable<TestServiceEvent>("content") ?: return
                    if (event.requestId != realPingRequestId) return
                    val tested = realPingGuids
                    val complete = event.status == "0" && realPingResults.containsAll(tested)
                    realPingRequestId = null
                    isTestingRealPing.value = false
                    realPingGuids = emptySet()
                    realPingResults.clear()
                    updateListAction.value = -1
                    // No automatic removal/sort on cancellation, errors or missing results.
                    if (complete) {
                        onTestsFinished(tested)
                    } else {
                        updateTestResultAction.value = TestMessage(
                            getApplication<AngApplication>().getString(R.string.connection_test_batch_failed),
                            TestStatus.Failure
                        )
                    }
                }
            }
        }
    }
}
