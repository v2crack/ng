package com.v2ray.ang.dto

import com.v2ray.ang.AppConfig.LOOPBACK
import com.v2ray.ang.AppConfig.PORT_SOCKS
import com.v2ray.ang.AppConfig.TAG_BLOCKED
import com.v2ray.ang.AppConfig.TAG_DIRECT
import com.v2ray.ang.AppConfig.TAG_PROXY
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.util.Utils

data class ProfileItem(
    val configVersion: Int = 4,
    val configType: EConfigType,
    var subscriptionId: String = "",
    var addedTime: Long = System.currentTimeMillis(),

    var remarks: String = "",
    var description: String? = null,
    var server: String? = null,
    var serverPort: String? = null,

    var password: String? = null,
    var method: String? = null,
    var flow: String? = null,
    var username: String? = null,

    var network: String? = null,
    var headerType: String? = null,
    var host: String? = null,
    var path: String? = null,
    var seed: String? = null,
    var quicSecurity: String? = null,
    var quicKey: String? = null,
    var mode: String? = null,
    var serviceName: String? = null,
    var authority: String? = null,
    var xhttpMode: String? = null,
    var xhttpExtra: String? = null,
    var finalMask: String? = null,
    var security: String? = null,
    var sni: String? = null,
    var alpn: String? = null,
    var fingerPrint: String? = null,
    var insecure: Boolean? = null,
    var echConfigList: String? = null,
    var echForceQuery: String? = null,
    var pinnedCA256: String? = null,

    var publicKey: String? = null,
    var shortId: String? = null,
    var spiderX: String? = null,
    var mldsa65Verify: String? = null,

    var secretKey: String? = null,
    var preSharedKey: String? = null,
    var localAddress: String? = null,
    var reserved: String? = null,
    var mtu: Int? = null,

    // Optional endpoint used only by the TCP ping (chained/CUSTOM profiles
    // may reach the real server through a relay that is not their `server`).
    var pingServer: String? = null,
    var pingPort: String? = null,
    var pingCandidates: List<String>? = null,

    var obfsPassword: String? = null,
    var portHopping: String? = null,
    var portHoppingInterval: String? = null,
    var pinSHA256: String? = null,
    var bandwidthDown: String? = null,
    var bandwidthUp: String? = null,

    var policyGroupType: String? = null,
    var policyGroupSubscriptionId: String? = null,
    var policyGroupFilter: String? = null,

    // AmneziaWG obfuscation (also used by warp/qwdtt over wireguard)
    var awgJc: Int? = null,
    var awgJmin: Int? = null,
    var awgJmax: Int? = null,
    var awgS1: Int? = null,
    var awgS2: Int? = null,
    // uint32 or "lo-hi" range; keep the original text.
    var awgH1: String? = null,
    var awgH2: String? = null,
    var awgH3: String? = null,
    var awgH4: String? = null,

    // AmneziaWG 3.x: extra paddings, signature packets and timings
    var awgS3: Int? = null,
    var awgS4: Int? = null,
    var awgI1: String? = null,
    var awgI2: String? = null,
    var awgI3: String? = null,
    var awgI4: String? = null,
    var awgI5: String? = null,
    var awgHeaderProtectionKey: String? = null,
    var awgContentPaddingAddition: String? = null,
    var awgRekeyAfterTime: String? = null,
    var awgRekeyTimeout: String? = null,
    var awgRejectAfterTime: String? = null,
    var awgKeepaliveTimeout: String? = null,
    var awgMaxHandshakeAttempts: String? = null,
    var awgRandomTrailers: String? = null,
    var awgDisableCookies: String? = null,
    var awgPersistentKeepalive: String? = null,
    /** DNS servers from the `[Interface]` section, comma-separated. */
    var awgDns: String? = null,

    // SSH proxy
    var sshPrivateKey: String? = null,
    var sshHostKey: String? = null,

    // QWDTT: JSON map of non-standard link parameters, passed through to the core
    var qwdttParams: String? = null,

    ) {
    companion object {
        fun create(configType: EConfigType): ProfileItem {
            return ProfileItem(configType = configType)
        }
    }

    fun getAllOutboundTags(): MutableList<String> {
        return mutableListOf(TAG_PROXY, TAG_DIRECT, TAG_BLOCKED)
    }

    fun getServerAddressAndPort(): String {
        if (server.isNullOrEmpty() && configType == EConfigType.CUSTOM) {
            return "$LOOPBACK:$PORT_SOCKS"
        }
        return Utils.getIpv6Address(server) + ":" + serverPort
    }

    /**
     * Connection-defining fields only: remarks, subscription, timestamps and
     * ping caches must not make two profiles different (or equal).
     */
    private fun identityFields(): List<Any?> = listOf(
        configType,
        server, serverPort, password, method, flow, username,

        network, headerType, host, path, seed,
        quicSecurity, quicKey, mode, serviceName, authority,
        xhttpMode, xhttpExtra, finalMask,

        security, sni, alpn, fingerPrint, insecure,
        echConfigList, echForceQuery, pinnedCA256,

        publicKey, shortId, spiderX, mldsa65Verify,

        secretKey, preSharedKey, localAddress, reserved, mtu,

        obfsPassword, portHopping, portHoppingInterval,
        pinSHA256, bandwidthDown, bandwidthUp,

        awgJc, awgJmin, awgJmax, awgS1, awgS2,
        awgH1, awgH2, awgH3, awgH4, awgS3, awgS4,
        awgI1, awgI2, awgI3, awgI4, awgI5,
        awgHeaderProtectionKey, awgContentPaddingAddition,
        awgRekeyAfterTime, awgRekeyTimeout, awgRejectAfterTime,
        awgKeepaliveTimeout, awgMaxHandshakeAttempts,
        awgRandomTrailers, awgDisableCookies, awgPersistentKeepalive, awgDns,

        sshPrivateKey, sshHostKey, qwdttParams,
    )

    override fun equals(other: Any?): Boolean {
        if (other !is ProfileItem) return false
        return identityFields() == other.identityFields()
    }

    override fun hashCode(): Int = identityFields().hashCode()
}