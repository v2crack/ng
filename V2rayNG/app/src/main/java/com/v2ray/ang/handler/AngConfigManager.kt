package com.v2ray.ang.handler

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import android.text.TextUtils
import com.v2ray.ang.AppConfig
import com.v2ray.ang.AppConfig.HY2
import com.v2ray.ang.dto.ProfileItem
import com.v2ray.ang.dto.SubscriptionCache
import com.v2ray.ang.dto.SubscriptionItem
import com.v2ray.ang.dto.SubscriptionUpdateResult
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.isNotNullEmpty
import com.v2ray.ang.fmt.AmneziaFmt
import com.v2ray.ang.fmt.AmneziaWgFmt
import com.v2ray.ang.fmt.CustomFmt
import com.v2ray.ang.fmt.Hysteria2Fmt
import com.v2ray.ang.fmt.PolicyGroupFmt
import com.v2ray.ang.fmt.QwdttFmt
import com.v2ray.ang.fmt.ShadowsocksFmt
import com.v2ray.ang.fmt.SocksFmt
import com.v2ray.ang.fmt.SshFmt
import com.v2ray.ang.fmt.TrojanFmt
import com.v2ray.ang.fmt.VlessFmt
import com.v2ray.ang.fmt.VmessFmt
import com.v2ray.ang.fmt.WarpFmt
import com.v2ray.ang.fmt.WireguardFmt
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.QRCodeDecoder
import com.v2ray.ang.util.Utils
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Base64

object AngConfigManager {
    private const val DEFAULT_SUBSCRIPTION_USER_AGENT = "Happ/4.10.1"


    /**
     * Shares the configuration to the clipboard.
     *
     * @param context The context.
     * @param guid The GUID of the configuration.
     * @return The result code.
     */
    fun share2Clipboard(context: Context, guid: String): Int {
        try {
            val conf = shareConfig(guid)
            if (TextUtils.isEmpty(conf)) {
                return -1
            }

            Utils.setClipboard(context, conf)

        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to share config to clipboard", e)
            return -1
        }
        return 0
    }

    /**
     * Shares non-custom configurations to the clipboard.
     *
     * @param context The context.
     * @param serverList The list of server GUIDs.
     * @return The number of configurations shared.
     */
    fun shareNonCustomConfigsToClipboard(context: Context, serverList: List<String>): Int {
        try {
            if (serverList.isEmpty()) return 0

            // If the group consists only of CUSTOM profiles — export as JSON array of raw configs
            val profiles = serverList.mapNotNull { guid ->
                MmkvManager.decodeServerConfig(guid)?.let { guid to it }
            }
            if (profiles.isNotEmpty() && profiles.all { it.second.configType == EConfigType.CUSTOM }) {
                val array = JSONArray()
                for ((guid, _) in profiles) {
                    val raw = MmkvManager.decodeServerRaw(guid)?.trim().orEmpty()
                    if (raw.isEmpty()) continue
                    try {
                        array.put(JSONObject(raw))
                    } catch (_: Exception) {
                        // skip invalid raw JSON
                    }
                }
                if (array.length() == 0) return -1
                Utils.setClipboard(context, array.toString())
                return array.length()
            }

            val sb = StringBuilder()
            for (guid in serverList) {
                val url = shareConfig(guid)
                if (TextUtils.isEmpty(url)) {
                    continue
                }
                sb.append(url)
                sb.appendLine()
            }
            if (sb.count() > 0) {
                Utils.setClipboard(context, sb.toString())
            }
            return sb.lines().count() - 1
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to share non-custom configs to clipboard", e)
            return -1
        }
    }

    /**
     * Shares the configuration as a QR code.
     *
     * @param guid The GUID of the configuration.
     * @return The QR code bitmap.
     */
    fun share2QRCode(guid: String): Bitmap? {
        try {
            val conf = shareConfig(guid)
            if (TextUtils.isEmpty(conf)) {
                return null
            }
            return QRCodeDecoder.createQRCode(conf)

        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to share config as QR code", e)
            return null
        }
    }

    /**
     * Shares the full content of the configuration to the clipboard.
     *
     * @param context The context.
     * @param guid The GUID of the configuration.
     * @return The result code.
     */
    fun shareFullContent2Clipboard(context: Context, guid: String?): Int {
        try {
            if (guid == null) return -1
            val result = V2rayConfigManager.getV2rayConfig(context, guid)
            if (result.status) {
                Utils.setClipboard(context, result.content)
            } else {
                return -1
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to share full content to clipboard", e)
            return -1
        }
        return 0
    }

    /**
     * Shares the configuration.
     *
     * @param guid The GUID of the configuration.
     * @return The configuration string.
     */
    fun shareConfig(guid: String): String {
        try {
            val config = MmkvManager.decodeServerConfig(guid) ?: return ""

            return config.configType.protocolScheme + when (config.configType) {
                EConfigType.VMESS -> VmessFmt.toUri(config)
                EConfigType.CUSTOM -> ""
                EConfigType.SHADOWSOCKS -> ShadowsocksFmt.toUri(config)
                EConfigType.SOCKS -> SocksFmt.toUri(config)
                EConfigType.HTTP -> ""
                EConfigType.VLESS -> VlessFmt.toUri(config)
                EConfigType.TROJAN -> TrojanFmt.toUri(config)
                EConfigType.WIREGUARD -> WireguardFmt.toUri(config)
                EConfigType.HYSTERIA2 -> Hysteria2Fmt.toUri(config)
                EConfigType.POLICYGROUP -> PolicyGroupFmt.toUri(config)
                EConfigType.AMNEZIAWG -> AmneziaWgFmt.toUri(config)
                EConfigType.SSH -> SshFmt.toUri(config)
                EConfigType.WARP -> WarpFmt.toUri(config)
                EConfigType.QWDTT -> QwdttFmt.toUri(config)
                else -> ""
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to share config for GUID: $guid", e)
            return ""
        }
    }

    /**
     * Imports a batch of configurations.
     *
     * @param server The server string.
     * @param subid The subscription ID.
     * @param append Whether to append the configurations.
     * @return A pair containing the number of configurations and subscriptions imported.
     */
    private fun parseBatchSubscription(servers: String?): Int {
        try {
            if (servers == null) {
                return 0
            }

            var count = 0
            servers.lines()
                .distinct()
                .forEach { str ->
                    val url = PrimeSubscription.normalize(str)
                    if (Utils.isValidSubUrl(url)) {
                        count += importUrlAsSubscription(url)
                    }
                }
            return count
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to parse batch subscription", e)
        }
        return 0
    }

    /**
     * Parses a batch of subscriptions.
     *
     * @param servers The servers string.
     * @return The number of subscriptions parsed.
     */
fun importBatchConfig(server: String?, subid: String, append: Boolean): Pair<Int, Int> {
    // An Amnezia `vpn://` key is a whole subscription: keep it as one group so
    // that pressing "update" re-applies the key and its containers later.
    val amneziaKey = server?.trim()
    if (amneziaKey != null && AmneziaFmt.isVpnKey(amneziaKey)) {
        val preview = AmneziaFmt.parse(amneziaKey)
        if (preview.profiles.isNotEmpty()) {
            var cached = MmkvManager.decodeSubscriptions()
                .firstOrNull { it.subscription.url == amneziaKey }
            if (cached == null) {
                val subItem = SubscriptionItem(
                    remarks = preview.title?.ifBlank { "Amnezia" } ?: "Amnezia",
                    url = amneziaKey,
                )
                MmkvManager.encodeSubscription("", subItem)
                cached = MmkvManager.decodeSubscriptions()
                    .firstOrNull { it.subscription.url == amneziaKey }
            }
            val result = cached?.let { updateConfigViaSub(it) } ?: SubscriptionUpdateResult()
            return result.configCount to if (result.successCount > 0) 1 else 0
        }
        if (preview.premiumKey) {
            return importAmneziaPremium(amneziaKey)
        }
        return 0 to 0
    }

    // ===== ПРОВЕРКА СКРЫТОЙ ПОДПИСКИ =====
    if (server != null && server.startsWith("vless://") && server.contains("data=")) {
        try {
            val hiddenResult = parseHiddenSubscriptionFromVless(server, subid)
            if (hiddenResult == true) {
                return Pair(1, 0)
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to parse hidden subscription", e)
        }
    }
    // ===== КОНЕЦ БЛОКА =====

    var count = parseBatchConfig(Utils.decode(server), subid, append)
    if (count <= 0) {
        count = parseBatchConfig(server, subid, append)
    }
    if (count <= 0) {
        count = parseCustomConfigServer(server, subid, append)
    }

    var countSub = parseBatchSubscription(server)
    if (countSub <= 0) {
        countSub = parseBatchSubscription(Utils.decode(server))
    }
    if (countSub > 0) {
        updateConfigViaSubAll()
    }

    return count to countSub
}

    /**
     * The gateway serves both VLESS and AmneziaWG for a Premium key. Use the
     * protocol requested by the key first and, for non-AWG keys, fall back to
     * AWG (UDP often works when VLESS endpoints are filtered). Cached device
     * keys are only reused for AWG requests.
     */
    private fun fetchGatewayConfigs(
        info: AmneziaGateway.KeyInfo,
        subItem: SubscriptionItem,
    ): List<AmneziaGateway.FetchResult> {
        val cachedPrivate = subItem.amneziaPrivateKey
            ?.takeIf { it.length == 44 && it.endsWith("=") && !it.contains("-") }
        val cachedPublicRaw = subItem.amneziaPublicKey?.takeIf { it.isNotBlank() }
        val cachedAwgPublic = cachedPublicRaw
            ?.takeIf { it.length == 44 && it.endsWith("=") && !it.contains("-") }
        // A non-AWG key is a UUID (or another opaque id), never the 44-char
        // base64 WireGuard public key.
        val cachedOtherPublic = cachedPublicRaw?.takeIf { it != cachedAwgPublic }

        // Try the protocol advertised by the key first. AWG is only a fallback
        // for keys that ask for something else; the previous code silently
        // replaced e.g. VLESS with AWG on every update.
        val attempts = buildList {
            add(info)
            if (!info.serviceProtocol.equals("awg", ignoreCase = true)) {
                add(info.copy(serviceProtocol = "awg"))
            }
        }
        attempts.forEach { candidate ->
            val isAwg = candidate.serviceProtocol.equals("awg", ignoreCase = true)
            try {
                val results = AmneziaGateway.fetchAllConfigs(
                    candidate,
                    if (isAwg) cachedPrivate else null,
                    if (isAwg) cachedAwgPublic else cachedOtherPublic,
                )
                if (results.isNotEmpty()) return results
            } catch (e: Exception) {
                LogUtil.w(
                    AppConfig.TAG,
                    "Amnezia gateway ${candidate.serviceProtocol} fetch failed: ${e.message}"
                )
            }
        }
        return emptyList()
    }

    /**
     * Imports a Premium/Free gateway key. The key itself has no server configs:
     * they are fetched from Amnezia's gateway and the generated device keys are
     * kept in [SubscriptionItem] so later updates do not look like new devices.
     */
    private fun importAmneziaPremium(rawKey: String): Pair<Int, Int> {
        val info = AmneziaGateway.parseKey(rawKey) ?: return 0 to 0
        var cached = MmkvManager.decodeSubscriptions()
            .firstOrNull { it.subscription.url == rawKey }
        val subItem = cached?.subscription ?: SubscriptionItem(
            remarks = info.name,
            url = rawKey,
            autoUpdate = true,
        )
        subItem.amneziaServiceType = info.serviceType
        subItem.amneziaServiceProtocol = info.serviceProtocol
        subItem.amneziaUserCountryCode = info.userCountryCode

        val fetched = try {
            fetchGatewayConfigs(info, subItem)
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Amnezia gateway import failed: ${e.message}")
            return 0 to 0
        }
        val first = fetched.firstOrNull() ?: return 0 to 0
        subItem.amneziaPrivateKey = first.privateKey
        subItem.amneziaPublicKey = first.publicKey
        subItem.amneziaServiceProtocol = first.serviceProtocol

        if (cached == null) {
            MmkvManager.encodeSubscription("", subItem)
            cached = MmkvManager.decodeSubscriptions()
                .firstOrNull { it.subscription.url == rawKey }
        } else {
            MmkvManager.encodeSubscription(cached.guid, subItem)
        }
        val guid = cached?.guid ?: return 0 to 0

        val profiles = buildAmneziaGatewayProfiles(fetched, info.name)
        if (profiles.isEmpty()) {
            LogUtil.e(AppConfig.TAG, "Amnezia gateway returned no profiles")
            return 0 to 0
        }
        val count = saveAmneziaProfiles(profiles, guid, subItem, append = false)
        if (count <= 0) return 0 to 0

        subItem.lastUpdated = System.currentTimeMillis()
        MmkvManager.encodeSubscription(guid, subItem)
        LogUtil.i(AppConfig.TAG, "Amnezia gateway subscription imported: ${subItem.remarks}, $count configs")
        return count to 1
    }

    /**
     * Re-fetches a Premium/Free subscription from the gateway. Old profiles
     * stay in place if the request fails, so a temporary network error does
     * not empty the group.
     */
    private fun updateAmneziaPremium(cache: SubscriptionCache, cancellation: SubscriptionUpdateCancellation? = null): SubscriptionUpdateResult {
        val subItem = cache.subscription
        val info = AmneziaGateway.parseKey(subItem.url) ?: return SubscriptionUpdateResult(failureCount = 1)
        subItem.amneziaServiceType = info.serviceType
        subItem.amneziaServiceProtocol = info.serviceProtocol
        subItem.amneziaUserCountryCode = info.userCountryCode

        val fetched = try {
            fetchGatewayConfigs(info, subItem)
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Amnezia gateway update failed: ${e.message}")
            return SubscriptionUpdateResult(failureCount = 1)
        }
        cancellation?.check()
        val first = fetched.firstOrNull() ?: return SubscriptionUpdateResult(failureCount = 1)
        val profiles = buildAmneziaGatewayProfiles(fetched, info.name)
        if (profiles.isEmpty()) {
            LogUtil.e(AppConfig.TAG, "Amnezia gateway update returned no profiles")
            return SubscriptionUpdateResult(failureCount = 1)
        }

        val count = saveAmneziaProfiles(profiles, cache.guid, subItem, append = false)
        if (count <= 0) return SubscriptionUpdateResult(failureCount = 1)

        subItem.amneziaPrivateKey = first.privateKey
        subItem.amneziaPublicKey = first.publicKey
        subItem.amneziaServiceProtocol = first.serviceProtocol
        if (subItem.remarks.isBlank()) subItem.remarks = info.name
        subItem.lastUpdated = System.currentTimeMillis()
        MmkvManager.encodeSubscription(cache.guid, subItem)
        LogUtil.i(AppConfig.TAG, "Amnezia gateway subscription updated: ${subItem.remarks}, $count configs")
        return SubscriptionUpdateResult(configCount = count, successCount = 1)
    }

    private fun buildAmneziaGatewayProfiles(
        results: List<AmneziaGateway.FetchResult>,
        baseName: String,
    ): List<AmneziaFmt.ParsedProfile> {
        val out = mutableListOf<AmneziaFmt.ParsedProfile>()
        for (result in results) {
            val location = result.countryName.ifBlank { result.countryCode }
            val label = if (location.isBlank()) baseName else "$baseName · $location"
            val parsed = AmneziaFmt.parseDecodedPayload(result.configText, label)
            parsed.profiles.forEach { profile ->
                if (profile.profile.remarks.isBlank()) profile.profile.remarks = label
                val raw = profile.rawConfig
                out += if (raw != null) {
                    profile.copy(
                        rawConfig = prepareGatewayConfig(raw, result.auxOutbounds, result.dnsConfig)
                    )
                } else {
                    profile
                }
            }
        }
        return out
    }

    /** Test seam for [prepareGatewayConfig]. */
    internal fun prepareGatewayConfigForTest(
        rawConfig: String,
        auxOutbounds: List<String>,
        dnsConfig: String? = null,
    ): String = prepareGatewayConfig(rawConfig, auxOutbounds, dnsConfig)

    /**
     * Makes a gateway config self-contained without changing how it works.
     *
     * The gateway returns what its own client runs: DNS from the provider's internal resolver
     * (`100.64.0.1:5353`), plus outbounds that reference helper tags by name. Location configs
     * usually ship without the helper definitions, so every reference is checked and either the
     * missing outbound is copied in from the default config or the reference is removed - Xray
     * refuses to start when a `dialerProxy`/rule points at a tag that does not exist.
     *
     * The DNS section and routing rules are deliberately left alone: replacing the internal
     * resolver with `tcp://1.1.1.1` sent DNS outside the tunnel, where provider networks drop it.
     *
     * [auxOutbounds] are the helper outbounds (`proxy-relay`, `proxy-google`, ...) of the
     * default config, as raw JSON.
     */
    private fun prepareGatewayConfig(
        rawConfig: String,
        auxOutbounds: List<String>,
        dnsConfig: String? = null,
    ): String {
        return try {
            val root = JSONObject(rawConfig)
            val outbounds = root.optJSONArray("outbounds")
                ?: JSONArray().also { root.put("outbounds", it) }

            // Locations that ship without a DNS section resolve through the VPN's configured
            // resolver, which may not exist in the provider network. Reuse the default config's
            // internal resolver instead; it is reachable through the tunnel.
            if (!root.has("dns") && !dnsConfig.isNullOrBlank()) {
                try {
                    root.put("dns", JSONObject(dnsConfig))
                } catch (e: Exception) {
                    Log.w(AppConfig.TAG, "Amnezia gateway default DNS is not valid JSON", e)
                }
            }

            val byTag = mutableMapOf<String, JSONObject>()
            for (i in 0 until outbounds.length()) {
                val outbound = outbounds.optJSONObject(i) ?: continue
                val tag = outbound.optString("tag").trim()
                if (tag.isNotEmpty()) byTag[tag] = outbound
            }
            val auxByTag = mutableMapOf<String, JSONObject>()
            auxOutbounds.forEach { text ->
                val outbound = try {
                    JSONObject(text)
                } catch (_: Exception) {
                    null
                } ?: return@forEach
                val tag = outbound.optString("tag").trim()
                if (tag.isNotEmpty()) auxByTag[tag] = outbound
            }

            fun ensureOutbound(tag: String): Boolean {
                if (byTag.containsKey(tag)) return true
                val aux = auxByTag[tag]
                if (aux != null) {
                    outbounds.put(aux)
                    byTag[tag] = aux
                    return true
                }
                if (tag == "dns-out") {
                    val created = JSONObject().apply {
                        put("tag", "dns-out")
                        put("protocol", "dns")
                    }
                    outbounds.put(created)
                    byTag[tag] = created
                    return true
                }
                if (tag == "block") {
                    val created = JSONObject().apply {
                        put("tag", "block")
                        put("protocol", "blackhole")
                    }
                    outbounds.put(created)
                    byTag[tag] = created
                    return true
                }
                if (tag == "direct") {
                    val created = JSONObject().apply {
                        put("tag", "direct")
                        put("protocol", "freedom")
                    }
                    outbounds.put(created)
                    byTag[tag] = created
                    return true
                }
                return false
            }

            // Helper outbounds referenced by any outbound's dialerProxy.
            for (i in 0 until outbounds.length()) {
                val outbound = outbounds.optJSONObject(i) ?: continue
                val stream = outbound.optJSONObject("streamSettings") ?: continue
                val sockopt = stream.optJSONObject("sockopt") ?: continue
                val dialer = sockopt.optString("dialerProxy").trim()
                if (dialer.isEmpty()) continue
                if (!ensureOutbound(dialer)) {
                    // A dangling reference would make Xray reject the whole config.
                    sockopt.remove("dialerProxy")
                    Log.w(
                        AppConfig.TAG,
                        "Amnezia gateway config referenced unknown outbound '$dialer', reference removed"
                    )
                }
            }

            // Rules and balancers must point at outbounds that exist as well.
            val routing = root.optJSONObject("routing")
            val rules = routing?.optJSONArray("rules")
            if (rules != null) {
                var index = 0
                while (index < rules.length()) {
                    val rule = rules.optJSONObject(index)
                    val tag = rule?.optString("outboundTag").orEmpty().trim()
                    if (tag.isEmpty() || ensureOutbound(tag)) {
                        index++
                        continue
                    }
                    Log.w(
                        AppConfig.TAG,
                        "Amnezia gateway rule referenced unknown outbound '$tag', rule dropped"
                    )
                    rules.remove(index)
                }
            }
            val balancers = routing?.optJSONArray("balancers")
            val fallback = "proxy"
            if (balancers != null) {
                for (i in 0 until balancers.length()) {
                    val balancer = balancers.optJSONObject(i) ?: continue
                    val tag = balancer.optString("fallbackTag").trim()
                    if (tag.isNotEmpty() && !ensureOutbound(tag)) {
                        balancer.put("fallbackTag", fallback)
                    }
                }
            }

            root.toString()
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to prepare gateway config", e)
            rawConfig
        }
    }

    private fun saveAmneziaProfiles(
        profiles: List<AmneziaFmt.ParsedProfile>,
        subid: String,
        subItem: SubscriptionItem?,
        append: Boolean,
    ): Int {
        val removedSelected = if (subid.isNotBlank() && !append) {
            MmkvManager.getSelectServer()
                ?.takeIf { it.isNotBlank() }
                ?.let { MmkvManager.decodeServerConfig(it) }
                ?.takeIf { it.subscriptionId == subid }
        } else {
            null
        }

        val configs = mutableListOf<ParsedConfig>()
        profiles.forEach { parsed ->
            val config = parsed.profile
            if (!matchesSubscriptionFilter(config, subItem)) return@forEach
            val rawConfig = parsed.rawConfig
            config.subscriptionId = subid
            config.description = generateDescription(config)
            configs.add(ParsedConfig(config, rawConfig))
        }
        if (configs.isEmpty()) return 0

        if (!append) MmkvManager.removeServerViaSubid(subid)
        val keyToProfile = batchSaveConfigs(configs, subid)
        findMatchedProfileKey(keyToProfile, removedSelected)?.let { MmkvManager.setSelectServer(it) }
        return configs.size
    }


    /**
     * Parses a batch of configurations.
     *
     * @param servers The servers string.
     * @param subid The subscription ID.
     * @param append Whether to append the configurations.
     * @return The number of configurations parsed.
     */
    /** One profile plus the raw config that must be stored for CUSTOM profiles. */
    private data class ParsedConfig(
        val profile: ProfileItem,
        val rawConfig: String? = null,
    )

    private fun parseBatchConfig(servers: String?, subid: String, append: Boolean): Int {
        try {
            if (servers == null) {
                return 0
            }
            //  Find the currently selected server that matches the subscription ID
            val removedSelected = if (subid.isNotBlank() && !append) {
                MmkvManager.getSelectServer()
                    .takeIf { it?.isNotBlank() == true }
                    ?.let { MmkvManager.decodeServerConfig(it) }
                    ?.takeIf { it.subscriptionId == subid }
            } else {
                null
            }

            val subItem = MmkvManager.decodeSubscription(subid)

            // Parse all configs first (no I/O during parsing)
            val configs = mutableListOf<ParsedConfig>()

            // An Amnezia subscription body is one vpn:// key, a list of keys or a
            // compressed containers JSON. It expands to several profiles at once.
            val amnezia = AmneziaFmt.parse(servers)
            if (amnezia.profiles.isNotEmpty()) {
                amnezia.profiles.forEach { parsed ->
                    val config = parsed.profile
                    if (!matchesSubscriptionFilter(config, subItem)) return@forEach
                    config.subscriptionId = subid
                    config.description = generateDescription(config)
                    configs.add(ParsedConfig(config, parsed.rawConfig))
                }
            } else {
                servers.lines()
                    .distinct()
                    .reversed()
                    .forEach { line ->
                        // A mixed body (e.g. one vpn:// key next to regular
                        // links) still expands every container of the key.
                        val vpn = if (AmneziaFmt.isVpnKey(line)) AmneziaFmt.parse(line) else null
                        if (vpn?.profiles?.isNotEmpty() == true) {
                            vpn.profiles.forEach { parsed ->
                                val config = parsed.profile
                                if (!matchesSubscriptionFilter(config, subItem)) return@forEach
                                config.subscriptionId = subid
                                config.description = generateDescription(config)
                                configs.add(ParsedConfig(config, parsed.rawConfig))
                            }
                        } else {
                            val config = parseConfig(line, subid, subItem)
                            if (config != null) {
                                configs.add(ParsedConfig(config))
                            }
                        }
                    }
            }

            // Batch save all parsed configs (only one serverList read/write)
            if (configs.isNotEmpty()) {
                if (!append) {
                    MmkvManager.removeServerViaSubid(subid)
                }
                val keyToProfile = batchSaveConfigs(configs, subid)
                val matchKey = findMatchedProfileKey(keyToProfile, removedSelected)
                matchKey?.let { MmkvManager.setSelectServer(it) }
            }

            return configs.size
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to parse batch config", e)
        }
        return 0
    }

    private fun matchesSubscriptionFilter(config: ProfileItem, subItem: SubscriptionItem?): Boolean {
        if (subItem?.filter.isNotNullEmpty() && config.remarks.isNotNullEmpty()) {
            return try {
                Regex(pattern = subItem?.filter.orEmpty())
                    .containsMatchIn(input = config.remarks)
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Invalid subscription filter", e)
                true
            }
        }
        return true
    }

    /**
     * Batch save configurations to reduce serverList read/write operations.
     * Reads serverList once, saves all configs, then writes serverList once.
     *
     * @param configs The list of parsed profiles to save.
     * @param subid The subscription ID.
     * @return Map of generated keys to their corresponding ProfileItem.
     */
    private fun batchSaveConfigs(configs: List<ParsedConfig>, subid: String): Map<String, ProfileItem> {
        val keyToProfile = mutableMapOf<String, ProfileItem>()

        // Read serverList once
        val serverList = MmkvManager.decodeServerList(subid)
        var needSetSelected = MmkvManager.getSelectServer().isNullOrBlank()

        configs.forEach { parsed ->
            val config = parsed.profile
            val key = Utils.getUuid()
            // Save profile directly without updating serverList
            MmkvManager.encodeProfileDirect(key, JsonUtil.toJson(config))
            parsed.rawConfig?.takeIf { it.isNotBlank() }?.let { raw ->
                MmkvManager.encodeServerRaw(key, raw)
            }

            if (!serverList.contains(key)) {
                serverList.add(0, key)
                if (needSetSelected) {
                    MmkvManager.setSelectServer(key)
                    needSetSelected = false
                }
            }
            keyToProfile[key] = config
        }

        // Write serverList once
        MmkvManager.encodeServerList(serverList, subid)
        return keyToProfile
    }

    /**
     * Finds a matched profile key from the given key-profile map using multi-level matching.
     * Matching priority (from highest to lowest):
     * 1. Exact match: server + port + password
     * 2. Match by remarks (exact match)
     * 3. Match by server + port
     * 4. Match by server only
     *
     * @param keyToProfile Map of server keys to their ProfileItem
     * @param target Target profile to match
     * @return Matched key or null
     */
    private fun findMatchedProfileKey(keyToProfile: Map<String, ProfileItem>, target: ProfileItem?): String? {
        if (keyToProfile.isEmpty() || target == null) return null

        // Level 1: Match by remarks
        if (target.remarks.isNotBlank()) {
            keyToProfile.entries.firstOrNull { (_, saved) ->
                isSameText(saved.remarks, target.remarks)
            }?.key?.let { return it }
        }

        // Level 2: Exact match (server + port + password)
        keyToProfile.entries.firstOrNull { (_, saved) ->
            isSameText(saved.server, target.server) &&
                    isSameText(saved.serverPort, target.serverPort) &&
                    isSameText(saved.password, target.password)
        }?.key?.let { return it }

        // Level 3: Match by server + port
        keyToProfile.entries.firstOrNull { (_, saved) ->
            isSameText(saved.server, target.server) &&
                    isSameText(saved.serverPort, target.serverPort)
        }?.key?.let { return it }

        // Level 4: Match by server only
        keyToProfile.entries.firstOrNull { (_, saved) ->
            isSameText(saved.server, target.server)
        }?.key?.let { return it }

        return null
    }

    /**
     * Case-insensitive trimmed string comparison.
     *
     * @param left First string
     * @param right Second string
     * @return True if both are non-empty and equal (case-insensitive, trimmed)
     */
    private fun isSameText(left: String?, right: String?): Boolean {
        if (left.isNullOrBlank() || right.isNullOrBlank()) return false
        return left.trim().equals(right.trim(), ignoreCase = true)
    }

    /**
     * Parses a custom configuration server.
     *
     * @param server The server string.
     * @param subid The subscription ID.
     * @param append Whether to append the configurations.
     * @return The number of configurations parsed.
     */
    private fun parseCustomConfigServer(server: String?, subid: String, append: Boolean): Int {
        if (server == null) {
            return 0
        }
        if (server.contains("inbounds")
            && server.contains("outbounds")
            && server.contains("routing")
        ) {
            try {
                val serverList: Array<Any> =
                    JsonUtil.fromJson(server, Array<Any>::class.java) ?: arrayOf()

                if (serverList.isNotEmpty()) {
                    if (!append) {
                        MmkvManager.removeServerViaSubid(subid)
                    }
                    var count = 0
                    for (srv in serverList.reversed()) {
                        val config = CustomFmt.parse(JsonUtil.toJson(srv))
                        config.subscriptionId = subid
                        config.description = generateDescription(config)
                        val key = MmkvManager.encodeServerConfig("", config)
                        MmkvManager.encodeServerRaw(key, JsonUtil.toJsonPretty(srv) ?: "")
                        count += 1
                    }
                    return count
                }
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to parse custom config server JSON array", e)
            }

            try {
                // For compatibility
                val config = CustomFmt.parse(server)
                config.subscriptionId = subid
                config.description = generateDescription(config)
                if (!append) {
                    MmkvManager.removeServerViaSubid(subid)
                }
                val key = MmkvManager.encodeServerConfig("", config)
                MmkvManager.encodeServerRaw(key, server)
                return 1
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to parse custom config server as single config", e)
            }
            return 0
        } else if (server.startsWith("[Interface]") && server.contains("[Peer]")) {
            try {
                // A WireGuard file with obfuscation keys is an AmneziaWG one.
                val isAmnezia = server.contains(Regex("(?im)^\\s*(jc|jmin|jmax|s1|s2|s3|s4|h1|h2|h3|h4|i1|i2|i3|i4|i5|headerprotectionkey|contentpaddingaddition|rekeyaftertime)\\s*="))
                val config = if (isAmnezia) {
                    AmneziaWgFmt.parseAwgConfFile(server)
                } else {
                    WireguardFmt.parseWireguardConfFile(server)
                }
                config.description = generateDescription(config)
                if (!append) {
                    MmkvManager.removeServerViaSubid(subid)
                }
                val key = MmkvManager.encodeServerConfig("", config)
                MmkvManager.encodeServerRaw(key, server)
                return 1
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to parse WireGuard config file", e)
            }
            return 0
        } else {
            return 0
        }
    }

    /**
     * Parses one configuration from a QR code or a text line.
     *
     * VLESS links with a `data=` parameter are additionally checked for a
     * hidden subscription; that path may perform network I/O and save profiles.
     *
     * @param str The configuration string.
     * @param subid The subscription ID.
     * @param subItem The subscription item.
     * @return The parsed ProfileItem or null if parsing fails or filtered out.
     */
    private fun parseConfig(
        str: String?,
        subid: String,
        subItem: SubscriptionItem?
    ): ProfileItem? {
        try {
            if (str == null || TextUtils.isEmpty(str)) {
                return null
            }
            if (AmneziaFmt.isVpnKey(str)) {
                val config = AmneziaFmt.parse(str).profiles.firstOrNull()?.profile ?: return null
                if (!matchesSubscriptionFilter(config, subItem)) return null
                config.subscriptionId = subid
                config.description = generateDescription(config)
                return config
            }
            // Check for hidden subscription in VLESS links with data parameter
            if (str.startsWith(EConfigType.VLESS.protocolScheme)) {
                val hiddenSubResult = parseHiddenSubscriptionFromVless(str, subid)
                if (hiddenSubResult != null) {
                    // This is a hidden subscription, not a server config
                    return null
                }
            }
            val config = if (str.startsWith(EConfigType.VMESS.protocolScheme)) {
                VmessFmt.parse(str)
            } else if (str.startsWith(EConfigType.SHADOWSOCKS.protocolScheme)) {
                ShadowsocksFmt.parse(str)
            } else if (str.startsWith(EConfigType.SOCKS.protocolScheme)) {
                SocksFmt.parse(str)
            } else if (str.startsWith(EConfigType.TROJAN.protocolScheme)) {
                TrojanFmt.parse(str)
            } else if (str.startsWith(EConfigType.VLESS.protocolScheme)) {
                VlessFmt.parse(str)
            } else if (str.startsWith(EConfigType.WIREGUARD.protocolScheme)) {
                WireguardFmt.parse(str)
            } else if (str.startsWith(EConfigType.HYSTERIA2.protocolScheme) || str.startsWith(HY2)) {
                Hysteria2Fmt.parse(str)
            } else if (str.startsWith(AppConfig.AMNEZIAWG) || str.startsWith(AppConfig.AWG)) {
                AmneziaWgFmt.parse(str)
            } else if (str.startsWith(AppConfig.SSH)) {
                SshFmt.parse(str)
            } else if (str.startsWith(AppConfig.WARP)) {
                WarpFmt.parse(str)
            } else if (str.startsWith(AppConfig.QWDTT) || str.startsWith(AppConfig.WDTT)) {
                QwdttFmt.parse(str)
            } else if (str.startsWith(EConfigType.POLICYGROUP.protocolScheme) || str.startsWith(AppConfig.GROUP)) {
                PolicyGroupFmt.parse(str)
            } else {
                null
            }

            if (config == null) {
                return null
            }

            // Apply filter
            if (subItem?.filter.isNotNullEmpty() && config.remarks.isNotNullEmpty()) {
                val matched = Regex(pattern = subItem?.filter.orEmpty())
                    .containsMatchIn(input = config.remarks)
                if (!matched) return null
            }

            config.subscriptionId = subid
            config.description = generateDescription(config)

            return config
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to parse config", e)
            return null
        }
    }

    /**
     * Parses a hidden subscription from a VLESS link with data parameter.
     *
     * @param str The VLESS link string.
     * @param subid The subscription ID.
     * @return True if a hidden subscription was found and processed, false otherwise.
     */
    private fun parseHiddenSubscriptionFromVless(str: String, subid: String): Boolean? {
        try {
            // Extract the query parameters from the VLESS URL
            val queryStart = str.indexOf('?')
            if (queryStart == -1) return null

            val fragmentStart = str.indexOf('#')
            val queryString = if (fragmentStart != -1) {
                str.substring(queryStart + 1, fragmentStart)
            } else {
                str.substring(queryStart + 1)
            }

            // Parse query parameters
            val params = queryString.split('&')
            val dataParam = params.firstOrNull { it.startsWith("data=") }?.substring(5)

            if (dataParam != null) {
                // URL decode the data parameter
                val decodedData = URLDecoder.decode(dataParam, StandardCharsets.UTF_8.toString())

                // Try to decode from base64
                try {
                    val base64Decoded = String(
                        Base64.getDecoder().decode(decodedData),
                        StandardCharsets.UTF_8
                    )
                    // Check if it's a valid subscription URL
                    if (base64Decoded.contains("://")) {
                        if (Utils.isValidSubUrl(base64Decoded)) {
                            // Import as a subscription
                            val subCount = importUrlAsSubscription(base64Decoded)
                            if (subCount > 0) {
                                val subscriptions = MmkvManager.decodeSubscriptions()
                                val newSub = subscriptions.firstOrNull {
                                    it.subscription.url == base64Decoded
                                }
                                if (newSub != null) {
                                    val cache = SubscriptionCache(
                                        guid = newSub.guid,
                                        subscription = newSub.subscription
                                    )
                                    val result = updateConfigViaSub(cache)
                                    if (result.successCount + result.configCount > 0) {
                                        return true
                                    }
                                }
                            }
                        } else {
                            val config = parseConfig(base64Decoded, subid, null)
                            if (config != null) {
                                // Save the server
                                val key = MmkvManager.encodeServerConfig("", config)
                                val serverList = MmkvManager.decodeServerList(subid)
                                if (!serverList.contains(key)) {
                                    serverList.add(0, key)
                                    MmkvManager.encodeServerList(serverList, subid)
                                }
                                return true
                            }
                        }
                    }
                } catch (e: IllegalArgumentException) {
                    // Not a valid base64 string; never log the decoded payload.
                    LogUtil.e(AppConfig.TAG, "Data parameter is not valid base64")
                }
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to parse hidden subscription from VLESS link", e)
        }
        return null
    }

    /**
     * Updates the configuration via all subscriptions.
     *
     * @return Detailed result of the subscription update operation.
     */
    fun updateConfigViaSubAll(cancellation: SubscriptionUpdateCancellation? = null): SubscriptionUpdateResult {
        return try {
            val subscriptions = MmkvManager.decodeSubscriptions()
            subscriptions.fold(SubscriptionUpdateResult()) { acc, subscription ->
                cancellation?.check()
                acc + updateConfigViaSub(subscription, cancellation)
            }
        } catch (e: Exception) {
            cancellation?.check()
            LogUtil.e(AppConfig.TAG, "Failed to update config via all subscriptions", e)
            SubscriptionUpdateResult()
        }
    }

    /**
     * Updates the configuration via a subscription.
     *
     * @param it The subscription item.
     * @return Subscription update result.
     */
    fun updateConfigViaSub(it: SubscriptionCache, cancellation: SubscriptionUpdateCancellation? = null): SubscriptionUpdateResult {
        try {
            cancellation?.check()
            // Check if disabled
            if (!it.subscription.enabled) {
                return SubscriptionUpdateResult(skipCount = 1)
            }

            // Validate subscription info
            if (TextUtils.isEmpty(it.guid)
                || TextUtils.isEmpty(it.subscription.remarks)
                || TextUtils.isEmpty(it.subscription.url)
            ) {
                return SubscriptionUpdateResult(skipCount = 1)
            }

            // Amnezia subscription key (`vpn://...`): the URL field holds the
            // key itself, so there is nothing to download over HTTP.
            val amneziaKey = it.subscription.url.trim()
            if (AmneziaFmt.isVpnKey(amneziaKey)) {
                if (AmneziaFmt.isPremiumKey(amneziaKey)) {
                    return updateAmneziaPremium(it, cancellation)
                }
                val count = parseConfigViaSub(amneziaKey, it.guid, false)
                return if (count > 0) {
                    if (it.subscription.remarks.isBlank()) {
                        it.subscription.remarks =
                            AmneziaFmt.parse(amneziaKey).title?.ifBlank { "Amnezia" } ?: "Amnezia"
                    }
                    it.subscription.lastUpdated = System.currentTimeMillis()
                    MmkvManager.encodeSubscription(it.guid, it.subscription)
                    LogUtil.i(
                        AppConfig.TAG,
                        "Amnezia subscription updated: ${it.subscription.remarks}, $count configs"
                    )
                    SubscriptionUpdateResult(configCount = count, successCount = 1)
                } else {
                    SubscriptionUpdateResult(failureCount = 1)
                }
            }

            // Legacy Community (/subs) is an ordinary HTTPS subscription.
            // Only the newer explicit channels use the custom binary protocol.
            if (it.subscription.isPermanent &&
                it.subscription.url.trimEnd('/').substringAfterLast('/') in setOf("community", "bypass")) {
                return try {
                    val ctx = com.v2ray.ang.AngApplication.application
                    // channel = last path segment of url (community / bypass)
                    val channel = it.subscription.url.trimEnd('/').substringAfterLast('/')
                    val body = CommunityClient.fetchSubscriptionBody(ctx, channel)
                    cancellation?.check()
                    if (body.isNullOrEmpty()) {
                        SubscriptionUpdateResult(failureCount = 1)
                    } else {
                        extractProfileTitle(body, null)?.let { title ->
                            it.subscription.remarks = title
                        }
                        val count = parseConfigViaSub(body, it.guid, false)
                        if (count > 0) {
                            it.subscription.lastUpdated = System.currentTimeMillis()
                            MmkvManager.encodeSubscription(it.guid, it.subscription)
                            LogUtil.i(AppConfig.TAG, "Community[$channel] updated: ${it.subscription.remarks}, $count configs")
                            SubscriptionUpdateResult(configCount = count, successCount = 1)
                        } else {
                            SubscriptionUpdateResult(failureCount = 1)
                        }
                    }
                } catch (e: Exception) {
                    cancellation?.check()
                    LogUtil.e(AppConfig.TAG, "Community subscription update failed", e)
                    SubscriptionUpdateResult(failureCount = 1)
                }
            }

            val url = HttpUtil.toIdnUrl(it.subscription.url)
            if (!Utils.isValidUrl(url)) {
                return SubscriptionUpdateResult(failureCount = 1)
            }
            if (!it.subscription.allowInsecureUrl) {
                if (!Utils.isValidSubUrl(url)) {
                    return SubscriptionUpdateResult(failureCount = 1)
                }
            }
            val userAgent = it.subscription.userAgent?.takeIf { agent -> agent.isNotBlank() }
                ?: DEFAULT_SUBSCRIPTION_USER_AGENT

            var httpResult: com.v2ray.ang.util.HttpContentResult? = null
            try {
                val httpPort = SettingsManager.getHttpPort()
                httpResult = HttpUtil.getUrlContentWithUserAgentAndHeaders(url, userAgent, 15000, httpPort, cancellation)
            } catch (e: Exception) {
                cancellation?.check()
                LogUtil.e(AppConfig.ANG_PACKAGE, "Update subscription: proxy not ready or other error", e)
            }
            if (httpResult == null || httpResult.content.isEmpty()) {
                try {
                    httpResult = HttpUtil.getUrlContentWithUserAgentAndHeaders(url, userAgent, cancellation = cancellation)
                } catch (e: Exception) {
                    cancellation?.check()
                    LogUtil.e(AppConfig.TAG, "Update subscription: Failed to get URL content with user agent", e)
                }
            }
            cancellation?.check()
            val configText = httpResult?.content.orEmpty()
            if (configText.isEmpty()) {
                return SubscriptionUpdateResult(failureCount = 1)
            }

            // Update subscription title from profile-title header or body comment when present
            extractProfileTitle(configText, httpResult?.headers)?.let { title ->
                it.subscription.remarks = title
            }

            val count = parseConfigViaSub(configText, it.guid, false)
            if (count > 0) {
                it.subscription.lastUpdated = System.currentTimeMillis()
                MmkvManager.encodeSubscription(it.guid, it.subscription)
                LogUtil.i(AppConfig.TAG, "Subscription updated: ${it.subscription.remarks}, $count configs")
                return SubscriptionUpdateResult(
                    configCount = count,
                    successCount = 1
                )
            } else {
                // Got response but no valid configs parsed
                return SubscriptionUpdateResult(failureCount = 1)
            }
        } catch (e: Exception) {
            cancellation?.check()
            LogUtil.e(AppConfig.TAG, "Failed to update config via subscription", e)
            return SubscriptionUpdateResult(failureCount = 1)
        }
    }

    /**
     * Parses the configuration via a subscription.
     *
     * @param server The server string.
     * @param subid The subscription ID.
     * @param append Whether to append the configurations.
     * @return The number of configurations parsed.
     */
    private fun parseConfigViaSub(server: String?, subid: String, append: Boolean): Int {
        var count = parseBatchConfig(Utils.decode(server), subid, append)
        if (count <= 0) {
            count = parseBatchConfig(server, subid, append)
        }
        if (count <= 0) {
            count = parseCustomConfigServer(server, subid, append)
        }
        return count
    }

    /**
     * Imports a URL as a subscription.
     *
     * @param url The URL.
     * @return The number of subscriptions imported.
     */
    private fun importUrlAsSubscription(url: String): Int {
        val subscriptions = MmkvManager.decodeSubscriptions()
        subscriptions.forEach {
            if (it.subscription.url == url) {
                return 0
            }
        }
        val uri = URI(Utils.fixIllegalUrl(url))
        val subItem = SubscriptionItem()
        subItem.remarks = uri.fragment ?: "import sub"
        subItem.url = url

        // Try once to fetch profile-title from the subscription response
        try {
            val result = HttpUtil.getUrlContentWithUserAgentAndHeaders(url, DEFAULT_SUBSCRIPTION_USER_AGENT)
            extractProfileTitle(result.content, result.headers)?.let { title ->
                subItem.remarks = title
            }
        } catch (_: Exception) {
            // keep default remarks (fragment or "import sub")
        }

        MmkvManager.encodeSubscription("", subItem)
        return 1
    }

    /**
     * Extracts subscription title from response headers (`profile-title`) or body (`#profile-title: NAME`).
     * Header value may be plain text or `base64:ABCD`.
     */
    fun extractProfileTitle(body: String?, headers: Map<String, String>?): String? {
        val h = headers?.entries?.firstOrNull { it.key.equals("profile-title", true) }?.value?.trim()
        if (!h.isNullOrBlank()) {
            if (h.startsWith("base64:", true)) {
                val b64 = h.substringAfter(':')
                return try {
                    String(
                        android.util.Base64.decode(b64, android.util.Base64.DEFAULT),
                        Charsets.UTF_8
                    ).trim().ifBlank { null }
                } catch (_: Exception) {
                    null
                }
            }
            return h
        }
        body?.lineSequence()?.forEach { line ->
            val t = line.trim()
            if (t.startsWith("#profile-title:", true)) {
                return t.substringAfter(':').trim().ifBlank { null }
            }
        }
        return null
    }

    /** Generates a description for the profile.
     *
     * @param profile The profile item.
     * @return The generated description.
     */
    /** Amnezia gateway profiles intentionally have no ping, like the official client. */
    fun isAmneziaGatewayProfile(profile: ProfileItem?): Boolean {
        val subId = profile?.subscriptionId.orEmpty()
        if (subId.isBlank()) return false
        return MmkvManager.decodeSubscription(subId)?.amneziaServiceType != null
    }

    fun isAmneziaGatewaySubscription(subId: String?): Boolean {
        if (subId.isNullOrBlank()) return false
        return MmkvManager.decodeSubscription(subId)?.amneziaServiceType != null
    }

    fun generateDescription(profile: ProfileItem): String {
        // Hide xxx:xxx:***/xxx.xxx.xxx.***
        val server = profile.server
        val port = profile.serverPort
        if (server.isNullOrBlank() && port.isNullOrBlank()) return ""

        val addrPart = server?.let {
            if (it.contains(":"))
                it.split(":").take(2).joinToString(":", postfix = ":***")
            else
                it.split('.').dropLast(1).joinToString(".", postfix = ".***")
        } ?: ""

        return "$addrPart : ${port ?: ""}"
    }
}
