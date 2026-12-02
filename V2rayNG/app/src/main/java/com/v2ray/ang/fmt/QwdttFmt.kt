package com.v2ray.ang.fmt

import com.v2ray.ang.AppConfig
import com.v2ray.ang.AppConfig.WIREGUARD_LOCAL_ADDRESS_V4
import com.v2ray.ang.dto.ProfileItem
import com.v2ray.ang.dto.V2rayConfig.OutboundBean
import com.v2ray.ang.dto.V2rayConfig.OutboundBean.OutSettingsBean
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.idnHost
import com.v2ray.ang.extension.nullIfBlank
import com.v2ray.ang.handler.V2rayConfigManager
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.Utils
import java.net.URI

object QwdttFmt : FmtBase() {

    // Query keys that map onto the standard wireguard-style profile fields
    private val KNOWN_KEYS = setOf(
        "publickey", "public_key", "peer", "presharedkey", "preshared_key",
        "address", "local_address", "mtu", "reserved", "privatekey", "private_key", "port"
    )

    /**
     * Parses a qWDTT share link (qwdtt://) into a ProfileItem.
     *
     * qWDTT relays run over WireGuard, so standard wg-style query keys are mapped onto the
     * corresponding profile fields; every other parameter is kept verbatim and passed through
     * to the core in the outbound settings.
     */
    fun parse(str: String): ProfileItem? {
        val config = ProfileItem.create(EConfigType.QWDTT)

        val uri = URI(Utils.fixIllegalUrl(str))
        config.remarks = Utils.decodeURIComponent(uri.fragment.orEmpty()).let { it.ifEmpty { "qWDTT" } }

        val host = uri.idnHost
        if (host.isNullOrBlank()) return null
        config.server = host
        config.serverPort = if (uri.port > 0) uri.port.toString() else queryOr(uri, "port") ?: "443"

        config.secretKey = uri.userInfo.orEmpty()

        val queryParam = if (uri.rawQuery.isNullOrEmpty()) emptyMap() else getQueryParam(uri)
        config.publicKey = (queryParam["publickey"] ?: queryParam["public_key"] ?: queryParam["peer"]).orEmpty()
        config.preSharedKey = (queryParam["presharedkey"] ?: queryParam["preshared_key"])?.nullIfBlank()
        config.localAddress = (queryParam["address"] ?: queryParam["local_address"]) ?: WIREGUARD_LOCAL_ADDRESS_V4
        config.mtu = Utils.parseInt(queryParam["mtu"] ?: AppConfig.WIREGUARD_LOCAL_MTU)
        config.reserved = queryParam["reserved"] ?: "0,0,0"

        // Pass the non-standard parameters through untouched.
        val extras = queryParam.filterKeys { it.lowercase() !in KNOWN_KEYS }
        if (extras.isNotEmpty()) {
            config.qwdttParams = JsonUtil.toJson(extras)
        }

        return config
    }

    private fun queryOr(uri: URI, key: String): String? {
        if (uri.rawQuery.isNullOrEmpty()) return null
        return getQueryParam(uri)[key]
    }

    /**
     * Converts a ProfileItem object to a qwdtt OutboundBean. The wireguard-style fields go to
     * their usual places; the extra link parameters are passed through as a "params" map.
     */
    fun toOutbound(profileItem: ProfileItem): OutboundBean? {
        val outboundBean = OutboundBean(
            protocol = EConfigType.QWDTT.name.lowercase(),
            settings = OutSettingsBean(
                secretKey = profileItem.secretKey,
                address = (profileItem.localAddress ?: WIREGUARD_LOCAL_ADDRESS_V4).split(","),
                peers = listOf(
                    OutSettingsBean.WireGuardBean().apply {
                        publicKey = profileItem.publicKey.orEmpty()
                        preSharedKey = profileItem.preSharedKey?.nullIfBlank()
                        endpoint = Utils.getIpv6Address(profileItem.server) + ":${profileItem.serverPort}"
                    }
                ),
                reserved = profileItem.reserved?.takeIf { it.isNotBlank() }
                    ?.split(",")?.filter { it.isNotBlank() }?.map { it.trim().toInt() },
                mtu = profileItem.mtu
            )
        )

        val rawExtras = profileItem.qwdttParams
        if (!rawExtras.isNullOrBlank()) {
            try {
                @Suppress("UNCHECKED_CAST")
                val extras = JsonUtil.fromJson(rawExtras, Map::class.java) as? Map<String, String>
                if (extras != null) {
                    outboundBean.settings?.params = extras
                }
            } catch (_: Exception) {
            }
        }

        return outboundBean
    }

    /**
     * Converts a ProfileItem object back to a qwdtt:// URI.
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
        val rawParams = config.qwdttParams
        if (!rawParams.isNullOrBlank()) {
            try {
                @Suppress("UNCHECKED_CAST")
                val extras = JsonUtil.fromJson(rawParams, Map::class.java) as? Map<String, String>
                extras?.forEach { (k, v) -> if (dicQuery.containsKey(k).not()) dicQuery[k] = v }
            } catch (_: Exception) {
            }
        }

        return "${AppConfig.QWDTT}${toUri(config, config.secretKey, dicQuery)}"
    }
}
