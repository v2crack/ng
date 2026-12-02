package com.v2ray.ang.fmt

import com.v2ray.ang.AppConfig
import com.v2ray.ang.AppConfig.WIREGUARD_LOCAL_ADDRESS_V4
import com.v2ray.ang.dto.ProfileItem
import com.v2ray.ang.dto.V2rayConfig.OutboundBean
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.idnHost
import com.v2ray.ang.extension.nullIfBlank
import com.v2ray.ang.handler.V2rayConfigManager
import com.v2ray.ang.util.Utils
import java.net.URI

object WarpFmt : FmtBase() {

    /** Default Cloudflare WARP endpoint. */
    private const val WARP_ENDPOINT_HOST = "engage.cloudflareclient.com"
    private const val WARP_ENDPOINT_PORT = "2408"

    /**
     * Parses a Cloudflare WARP share link (warp://) into a ProfileItem.
     *
     * Accepted shapes:
     *  - warp://<privateKey>@engage.cloudflareclient.com:2408?publickey=...&address=...&reserved=...
     *  - warp://<privateKey>  (endpoint defaults to the WARP one)
     *  - warp://<privateKey>?peer=<publicKey>&...
     *
     * The private key must come from a WARP registration (e.g. wgcf); it is not generated here.
     */
    fun parse(str: String): ProfileItem? {
        val config = ProfileItem.create(EConfigType.WARP)

        val uri = URI(Utils.fixIllegalUrl(str))
        val queryParam = if (uri.rawQuery.isNullOrEmpty()) emptyMap() else getQueryParam(uri)

        config.remarks = Utils.decodeURIComponent(uri.fragment.orEmpty()).let {
            it.ifEmpty { "Cloudflare WARP" }
        }

        val host = uri.idnHost
        config.server = if (host.isNullOrBlank()) WARP_ENDPOINT_HOST else host
        config.serverPort = if (uri.port > 0) uri.port.toString() else WARP_ENDPOINT_PORT

        config.secretKey = uri.userInfo.orEmpty()
        if (config.secretKey.isNullOrBlank()) {
            // Some generators put the key as the first path segment: warp://<key>/...
            config.secretKey = uri.path?.trim('/')?.takeWhile { it != '/' }.orEmpty()
        }
        if (config.secretKey.isNullOrBlank()) return null

        val peerKey = queryParam["publickey"] ?: queryParam["peer"]
        config.publicKey = peerKey.orEmpty()
        config.localAddress = queryParam["address"] ?: "172.16.0.2/32"
        config.preSharedKey = queryParam["presharedkey"]?.nullIfBlank()
        config.mtu = Utils.parseInt(queryParam["mtu"] ?: AppConfig.WIREGUARD_LOCAL_MTU)
        val reserved = queryParam["reserved"]
        config.reserved = when {
            reserved != null -> reserved
            else -> "0,0,0"
        }

        return config
    }

    /**
     * Converts a ProfileItem object to a wireguard OutboundBean for WARP.
     */
    fun toOutbound(profileItem: ProfileItem): OutboundBean? {
        val outboundBean = V2rayConfigManager.createInitOutbound(EConfigType.WIREGUARD)

        outboundBean?.settings?.let { wireguard ->
            wireguard.secretKey = profileItem.secretKey
            wireguard.address = (profileItem.localAddress ?: "172.16.0.2/32").split(",")
            wireguard.peers?.firstOrNull()?.let { peer ->
                peer.publicKey = profileItem.publicKey.orEmpty()
                peer.preSharedKey = profileItem.preSharedKey?.nullIfBlank()
                peer.endpoint = Utils.getIpv6Address(
                    profileItem.server?.takeIf { it.isNotBlank() } ?: WARP_ENDPOINT_HOST
                ) + ":${profileItem.serverPort}"
            }
            wireguard.mtu = profileItem.mtu
            wireguard.reserved = profileItem.reserved?.takeIf { it.isNotBlank() }
                ?.split(",")?.filter { it.isNotBlank() }?.map { it.trim().toInt() }
        }

        return outboundBean
    }

    /**
     * Converts a ProfileItem object back to a warp:// URI.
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

        return "${AppConfig.WARP}${toUri(config, config.secretKey, dicQuery)}"
    }
}
