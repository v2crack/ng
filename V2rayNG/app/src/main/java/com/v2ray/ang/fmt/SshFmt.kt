package com.v2ray.ang.fmt

import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.ProfileItem
import com.v2ray.ang.dto.V2rayConfig.OutboundBean
import com.v2ray.ang.dto.V2rayConfig.OutboundBean.OutSettingsBean
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.idnHost
import com.v2ray.ang.extension.nullIfBlank
import com.v2ray.ang.handler.V2rayConfigManager
import com.v2ray.ang.util.Utils
import java.net.URI

object SshFmt : FmtBase() {

    /**
     * Parses an SSH proxy share link (ssh://) into a ProfileItem.
     *
     * Supported forms: ssh://user:pass@host:port, with optional query parameters
     * private_key / host_key and a fragment for the name.
     */
    fun parse(str: String): ProfileItem {
        val config = ProfileItem.create(EConfigType.SSH)

        val uri = URI(Utils.fixIllegalUrl(str))
        config.remarks = Utils.decodeURIComponent(uri.fragment.orEmpty()).let { it.ifEmpty { "none" } }
        config.server = uri.idnHost
        config.serverPort = if (uri.port > 0) uri.port.toString() else "22"

        val userInfo = uri.userInfo.orEmpty()
        if (userInfo.contains(":")) {
            val idx = userInfo.indexOf(':')
            config.username = Utils.decodeURIComponent(userInfo.substring(0, idx))
            config.password = Utils.decodeURIComponent(userInfo.substring(idx + 1))
        } else {
            config.username = Utils.decodeURIComponent(userInfo)
        }

        if (!uri.rawQuery.isNullOrEmpty()) {
            val queryParam = getQueryParam(uri)
            config.sshPrivateKey = queryParam["private_key"]?.nullIfBlank()
                ?: queryParam["privateKey"]?.nullIfBlank()
            config.sshHostKey = queryParam["host_key"]?.nullIfBlank()
                ?: queryParam["hostKey"]?.nullIfBlank()
                ?: queryParam["fingerprint"]?.nullIfBlank()
        }

        return config
    }

    /**
     * Converts a ProfileItem object to an ssh OutboundBean.
     */
    fun toOutbound(profileItem: ProfileItem): OutboundBean? {
        val outboundBean = OutboundBean(
            protocol = EConfigType.SSH.name.lowercase(),
            settings = OutSettingsBean(
                vnext = listOf(
                    OutSettingsBean.VnextBean(
                        address = Utils.getIpv6Address(profileItem.server),
                        port = profileItem.serverPort?.toIntOrNull() ?: 22,
                        users = listOf(OutSettingsBean.VnextBean.UsersBean())
                    )
                )
            )
        )

        outboundBean.settings?.let { settings ->
            settings.user = profileItem.username
            settings.privateKey = profileItem.sshPrivateKey?.nullIfBlank()
            settings.hostKey = profileItem.sshHostKey?.nullIfBlank()?.let { listOf(it) }
        }

        return outboundBean
    }

    /**
     * Converts a ProfileItem object back to an ssh:// URI.
     */
    fun toUri(config: ProfileItem): String {
        val dicQuery = HashMap<String, String>()

        config.sshPrivateKey?.nullIfBlank()?.let { dicQuery["private_key"] = it }
        config.sshHostKey?.nullIfBlank()?.let { dicQuery["host_key"] = it }

        val userInfo = buildString {
            append(config.username ?: "")
            if (!config.password.isNullOrBlank()) {
                append(":")
                append(config.password)
            }
        }

        return "${AppConfig.SSH}${toUri(config, userInfo, dicQuery)}"
    }
}
