package com.v2ray.ang.fmt

import com.v2ray.ang.AppConfig
import com.v2ray.ang.AppConfig.WIREGUARD_LOCAL_ADDRESS_V4
import com.v2ray.ang.dto.ProfileItem
import com.v2ray.ang.dto.V2rayConfig.OutboundBean
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.idnHost
import com.v2ray.ang.extension.nullIfBlank
import com.v2ray.ang.handler.V2rayConfigManager
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.Utils
import java.net.URI

object AmneziaWgFmt : FmtBase() {

    /**
     * Parses an AmneziaWG share link (amneziawg:// or awg://) into a ProfileItem.
     *
     * The link shape matches the WireGuard one, plus the obfuscation parameters
     * JC / Jmin / Jmax / S1 / S2 / H1-H4 in the query.
     */
    fun parse(str: String): ProfileItem? {
        val config = ProfileItem.create(EConfigType.AMNEZIAWG)

        val uri = URI(Utils.fixIllegalUrl(str))
        if (uri.rawQuery.isNullOrEmpty()) return null
        val queryParam = getQueryParam(uri)

        config.remarks = Utils.decodeURIComponent(uri.fragment.orEmpty()).let { it.ifEmpty { "none" } }
        config.server = uri.idnHost
        config.serverPort = if (uri.port > 0) uri.port.toString() else queryParam["port"] ?: "443"

        config.secretKey = uri.userInfo.orEmpty()
        config.localAddress = queryParam["address"] ?: WIREGUARD_LOCAL_ADDRESS_V4
        config.publicKey = queryParam["publickey"].orEmpty()
        config.preSharedKey = queryParam["presharedkey"]?.nullIfBlank()
        config.mtu = Utils.parseInt(queryParam["mtu"] ?: AppConfig.WIREGUARD_LOCAL_MTU)
        config.reserved = queryParam["reserved"] ?: "0,0,0"
        config.awgDns = queryParam["dns"]?.nullIfBlank()

        // AmneziaWG obfuscation parameters (accepted in both upper and lower case)
        config.awgJc = Utils.parseInt(queryParam["jc"] ?: queryParam["Jc"])
        config.awgJmin = Utils.parseInt(queryParam["jmin"] ?: queryParam["Jmin"])
        config.awgJmax = Utils.parseInt(queryParam["jmax"] ?: queryParam["Jmax"])
        config.awgS1 = Utils.parseInt(queryParam["s1"] ?: queryParam["S1"])
        config.awgS2 = Utils.parseInt(queryParam["s2"] ?: queryParam["S2"])
        config.awgS3 = Utils.parseInt(queryParam["s3"] ?: queryParam["S3"])
        config.awgS4 = Utils.parseInt(queryParam["s4"] ?: queryParam["S4"])
        config.awgH1 = (queryParam["h1"] ?: queryParam["H1"])?.nullIfBlank()
        config.awgH2 = (queryParam["h2"] ?: queryParam["H2"])?.nullIfBlank()
        config.awgH3 = (queryParam["h3"] ?: queryParam["H3"])?.nullIfBlank()
        config.awgH4 = (queryParam["h4"] ?: queryParam["H4"])?.nullIfBlank()
        config.awgI1 = queryParam["i1"] ?: queryParam["I1"]
        config.awgI2 = queryParam["i2"] ?: queryParam["I2"]
        config.awgI3 = queryParam["i3"] ?: queryParam["I3"]
        config.awgI4 = queryParam["i4"] ?: queryParam["I4"]
        config.awgI5 = queryParam["i5"] ?: queryParam["I5"]
        config.awgHeaderProtectionKey = queryParam["headerprotectionkey"]
            ?: queryParam["header_protection_key"]
        config.awgContentPaddingAddition = queryParam["contentpaddingaddition"]
            ?: queryParam["content_padding_addition"]
        config.awgRekeyAfterTime = queryParam["rekeyaftertime"] ?: queryParam["rekey_after_time"]
        config.awgRekeyTimeout = queryParam["rekeytimeout"] ?: queryParam["rekey_timeout"]
        config.awgRejectAfterTime = queryParam["rejectaftertime"] ?: queryParam["reject_after_time"]
        config.awgKeepaliveTimeout = queryParam["keepalivetimeout"] ?: queryParam["keepalive_timeout"]
        config.awgMaxHandshakeAttempts = queryParam["maxhandshakeattempts"]
            ?: queryParam["max_handshake_attempts"]
        config.awgRandomTrailers = queryParam["randomtrailers"] ?: queryParam["random_trailers"]
        config.awgDisableCookies = queryParam["disablecookies"] ?: queryParam["disable_cookies"]

        return config
    }

    /**
     * Parses an AmneziaWG configuration file (with [Interface] / [Peer] sections and the
     * JC/Jmin/Jmax/S1/S2/H1-H4 keys) into a ProfileItem.
     */
    fun parseAwgConfFile(str: String): ProfileItem {
        val config = ProfileItem.create(EConfigType.AMNEZIAWG)

        val interfaceParams: MutableMap<String, String> = mutableMapOf()
        val peerParams: MutableMap<String, String> = mutableMapOf()

        var currentSection: String? = null

        str.lines().forEach { line ->
            val trimmedLine = line.trim()
            if (trimmedLine.isEmpty() || trimmedLine.startsWith("#")) return@forEach

            when {
                trimmedLine.startsWith("[Interface]", ignoreCase = true) -> currentSection = "Interface"
                trimmedLine.startsWith("[Peer]", ignoreCase = true) -> currentSection = "Peer"
                else -> {
                    if (currentSection != null) {
                        val parts = trimmedLine.split("=", limit = 2).map { it.trim() }
                        if (parts.size == 2) {
                            val key = parts[0].lowercase()
                            val value = parts[1]
                            when (currentSection) {
                                "Interface" -> interfaceParams[key] = value
                                "Peer" -> peerParams[key] = value
                            }
                        }
                    }
                }
            }
        }

        config.secretKey = interfaceParams["privatekey"].orEmpty()
        config.remarks = "awg-" + System.currentTimeMillis()
        config.localAddress = interfaceParams["address"] ?: WIREGUARD_LOCAL_ADDRESS_V4
        config.mtu = Utils.parseInt(interfaceParams["mtu"] ?: AppConfig.WIREGUARD_LOCAL_MTU)
        config.publicKey = peerParams["publickey"].orEmpty()
        config.preSharedKey = peerParams["presharedkey"]?.nullIfBlank()
        val endpoint = peerParams["endpoint"].orEmpty()
        val endpointParts = endpoint.split(":", limit = 2)
        if (endpointParts.size == 2) {
            config.server = endpointParts[0]
            config.serverPort = endpointParts[1]
        } else {
            config.server = endpoint
            config.serverPort = ""
        }
        config.reserved = peerParams["reserved"] ?: "0,0,0"
        config.awgPersistentKeepalive = peerParams["persistentkeepalive"]
            ?: peerParams["persistent_keepalive"]

        config.awgJc = Utils.parseInt(interfaceParams["jc"])
        config.awgJmin = Utils.parseInt(interfaceParams["jmin"])
        config.awgJmax = Utils.parseInt(interfaceParams["jmax"])
        config.awgS1 = Utils.parseInt(interfaceParams["s1"])
        config.awgS2 = Utils.parseInt(interfaceParams["s2"])
        config.awgS3 = Utils.parseInt(interfaceParams["s3"])
        config.awgS4 = Utils.parseInt(interfaceParams["s4"])
        config.awgH1 = interfaceParams["h1"]?.nullIfBlank()
        config.awgH2 = interfaceParams["h2"]?.nullIfBlank()
        config.awgH3 = interfaceParams["h3"]?.nullIfBlank()
        config.awgH4 = interfaceParams["h4"]?.nullIfBlank()
        config.awgDns = interfaceParams["dns"]?.nullIfBlank()

        // AmneziaWG 3.x fields, kept verbatim for the engine.
        config.awgI1 = interfaceParams["i1"]
        config.awgI2 = interfaceParams["i2"]
        config.awgI3 = interfaceParams["i3"]
        config.awgI4 = interfaceParams["i4"]
        config.awgI5 = interfaceParams["i5"]
        config.awgHeaderProtectionKey = interfaceParams["headerprotectionkey"]
            ?: interfaceParams["header_protection_key"]
        config.awgContentPaddingAddition = interfaceParams["contentpaddingaddition"]
            ?: interfaceParams["content_padding_addition"]
        config.awgRekeyAfterTime = interfaceParams["rekeyaftertime"]
            ?: interfaceParams["rekey_after_time"]
        config.awgRekeyTimeout = interfaceParams["rekeytimeout"]
            ?: interfaceParams["rekey_timeout"]
        config.awgRejectAfterTime = interfaceParams["rejectaftertime"]
            ?: interfaceParams["reject_after_time"]
        config.awgKeepaliveTimeout = interfaceParams["keepalivetimeout"]
            ?: interfaceParams["keepalive_timeout"]
        config.awgMaxHandshakeAttempts = interfaceParams["maxhandshakeattempts"]
            ?: interfaceParams["max_handshake_attempts"]
        config.awgRandomTrailers = interfaceParams["randomtrailers"]
            ?: interfaceParams["random_trailers"]
        config.awgDisableCookies = interfaceParams["disablecookies"]
            ?: interfaceParams["disable_cookies"]

        return config
    }

    /** True when at least one AmneziaWG obfuscation parameter is set. */
    fun hasObfuscation(config: ProfileItem): Boolean =
        config.awgJc != null || config.awgJmin != null || config.awgJmax != null ||
                config.awgS1 != null || config.awgS2 != null ||
                config.awgS3 != null || config.awgS4 != null ||
                config.awgH1 != null || config.awgH2 != null ||
                config.awgH3 != null || config.awgH4 != null ||
                config.awgI1 != null || config.awgHeaderProtectionKey != null

    /**
     * Converts a ProfileItem object to a wireguard OutboundBean with AmneziaWG parameters.
     */
    fun toOutbound(profileItem: ProfileItem): OutboundBean? {
        val outboundBean = V2rayConfigManager.createInitOutbound(EConfigType.WIREGUARD)

        outboundBean?.settings?.let { wireguard ->
            wireguard.secretKey = profileItem.secretKey
            wireguard.address = (profileItem.localAddress ?: WIREGUARD_LOCAL_ADDRESS_V4).split(",")
            wireguard.peers?.firstOrNull()?.let { peer ->
                peer.publicKey = profileItem.publicKey.orEmpty()
                peer.preSharedKey = profileItem.preSharedKey?.nullIfBlank()
                peer.endpoint = Utils.getIpv6Address(profileItem.server) + ":${profileItem.serverPort}"
            }
            wireguard.mtu = profileItem.mtu
            wireguard.reserved = profileItem.reserved?.takeIf { it.isNotBlank() }
                ?.split(",")?.filter { it.isNotBlank() }?.map { it.trim().toInt() }

            // Extra fields: stock cores ignore them, patched ones use them.
            wireguard.jc = profileItem.awgJc
            wireguard.jmin = profileItem.awgJmin
            wireguard.jmax = profileItem.awgJmax
            wireguard.s1 = profileItem.awgS1
            wireguard.s2 = profileItem.awgS2
            wireguard.h1 = profileItem.awgH1?.toLongOrNull()
            wireguard.h2 = profileItem.awgH2?.toLongOrNull()
            wireguard.h3 = profileItem.awgH3?.toLongOrNull()
            wireguard.h4 = profileItem.awgH4?.toLongOrNull()
        }

        return outboundBean
    }

    /**
     * Converts a ProfileItem object back to an amneziawg:// URI.
     */
    fun toUri(config: ProfileItem): String {
        val dicQuery = HashMap<String, String>()

        dicQuery["publickey"] = config.publicKey.orEmpty()
        if (config.reserved != null) {
            dicQuery["reserved"] = config.reserved.orEmpty()
        }
        dicQuery["address"] = config.localAddress.orEmpty()
        if (config.mtu != null) {
            dicQuery["mtu"] = config.mtu.toString()
        }
        if (config.preSharedKey != null) {
            dicQuery["presharedkey"] = config.preSharedKey.orEmpty()
        }
        config.awgJc?.let { dicQuery["jc"] = it.toString() }
        config.awgJmin?.let { dicQuery["jmin"] = it.toString() }
        config.awgJmax?.let { dicQuery["jmax"] = it.toString() }
        config.awgS1?.let { dicQuery["s1"] = it.toString() }
        config.awgS2?.let { dicQuery["s2"] = it.toString() }
        config.awgS3?.let { dicQuery["s3"] = it.toString() }
        config.awgS4?.let { dicQuery["s4"] = it.toString() }
        config.awgH1?.let { dicQuery["h1"] = it }
        config.awgH2?.let { dicQuery["h2"] = it }
        config.awgH3?.let { dicQuery["h3"] = it }
        config.awgH4?.let { dicQuery["h4"] = it }
        config.awgI1?.let { dicQuery["i1"] = it }
        config.awgI2?.let { dicQuery["i2"] = it }
        config.awgI3?.let { dicQuery["i3"] = it }
        config.awgI4?.let { dicQuery["i4"] = it }
        config.awgI5?.let { dicQuery["i5"] = it }
        config.awgHeaderProtectionKey?.let { dicQuery["headerprotectionkey"] = it }
        config.awgContentPaddingAddition?.let { dicQuery["contentpaddingaddition"] = it }
        config.awgRekeyAfterTime?.let { dicQuery["rekeyaftertime"] = it }
        config.awgRekeyTimeout?.let { dicQuery["rekeytimeout"] = it }
        config.awgRejectAfterTime?.let { dicQuery["rejectaftertime"] = it }
        config.awgKeepaliveTimeout?.let { dicQuery["keepalivetimeout"] = it }
        config.awgMaxHandshakeAttempts?.let { dicQuery["maxhandshakeattempts"] = it }
        config.awgRandomTrailers?.let { dicQuery["randomtrailers"] = it }
        config.awgDisableCookies?.let { dicQuery["disablecookies"] = it }
        config.awgDns?.let { dicQuery["dns"] = it }

        return "${AppConfig.AMNEZIAWG}${toUri(config, config.secretKey, dicQuery)}"
    }

    /** Payload for the embedded amneziawg-go engine (libawg.aar / AndroidLibAWG). */
    private data class AwgEngineJunk(
        val jc: Int? = null,
        val jmin: Int? = null,
        val jmax: Int? = null,
        val s1: Int? = null,
        val s2: Int? = null,
        val s3: Int? = null,
        val s4: Int? = null,
        val h1: String? = null,
        val h2: String? = null,
        val h3: String? = null,
        val h4: String? = null,
        val i1: String? = null,
        val i2: String? = null,
        val i3: String? = null,
        val i4: String? = null,
        val i5: String? = null,
        val headerProtectionKey: String? = null,
        val contentPaddingAddition: String? = null,
        val rekeyAfterTime: String? = null,
        val rekeyTimeout: String? = null,
        val rejectAfterTime: String? = null,
        val keepaliveTimeout: String? = null,
        val maxHandshakeAttempts: String? = null,
        val randomTrailers: String? = null,
        val disableCookies: String? = null,
    )

    private data class AwgEnginePeer(
        val publicKey: String,
        val preSharedKey: String?,
        val endpoint: String,
        val allowedIps: List<String>,
        val persistentKeepalive: String? = null,
    )

    private data class AwgEngineConfig(
        val privateKey: String,
        val addresses: List<String>,
        val junk: AwgEngineJunk,
        val peers: List<AwgEnginePeer>,
    )

    /**
     * Serializes the profile into the JSON consumed by AwgController.startLoop.
     * Returns null when mandatory fields (server, port, keys) are missing.
     */
    fun toAwgJson(profileItem: ProfileItem): String? {
        val server = profileItem.server.orEmpty()
        val port = profileItem.serverPort.orEmpty()
        val secretKey = profileItem.secretKey.orEmpty()
        val publicKey = profileItem.publicKey.orEmpty()
        if (server.isEmpty() || port.isEmpty() || secretKey.isEmpty() || publicKey.isEmpty()) {
            return null
        }

        val addresses = (profileItem.localAddress ?: WIREGUARD_LOCAL_ADDRESS_V4)
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val config = AwgEngineConfig(
            privateKey = secretKey,
            addresses = addresses,
            junk = AwgEngineJunk(
                jc = profileItem.awgJc,
                jmin = profileItem.awgJmin,
                jmax = profileItem.awgJmax,
                s1 = profileItem.awgS1,
                s2 = profileItem.awgS2,
                s3 = profileItem.awgS3,
                s4 = profileItem.awgS4,
                h1 = profileItem.awgH1,
                h2 = profileItem.awgH2,
                h3 = profileItem.awgH3,
                h4 = profileItem.awgH4,
                i1 = profileItem.awgI1,
                i2 = profileItem.awgI2,
                i3 = profileItem.awgI3,
                i4 = profileItem.awgI4,
                i5 = profileItem.awgI5,
                headerProtectionKey = profileItem.awgHeaderProtectionKey,
                contentPaddingAddition = profileItem.awgContentPaddingAddition,
                rekeyAfterTime = profileItem.awgRekeyAfterTime,
                rekeyTimeout = profileItem.awgRekeyTimeout,
                rejectAfterTime = profileItem.awgRejectAfterTime,
                keepaliveTimeout = profileItem.awgKeepaliveTimeout,
                maxHandshakeAttempts = profileItem.awgMaxHandshakeAttempts,
                randomTrailers = profileItem.awgRandomTrailers,
                disableCookies = profileItem.awgDisableCookies,
            ),
            peers = listOf(
                AwgEnginePeer(
                    publicKey = publicKey,
                    preSharedKey = profileItem.preSharedKey?.nullIfBlank(),
                    endpoint = Utils.getIpv6Address(server) + ":" + port,
                    // The engine gets the whole TUN; routing is decided by the VPN builder.
                    allowedIps = listOf("0.0.0.0/0", "::/0"),
                    persistentKeepalive = profileItem.awgPersistentKeepalive ?: "25",
                )
            ),
        )
        return JsonUtil.toJson(config)
    }
}
