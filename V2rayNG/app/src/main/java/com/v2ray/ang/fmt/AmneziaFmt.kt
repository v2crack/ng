package com.v2ray.ang.fmt

import android.util.Log
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.util.Utils
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.Inflater

/**
 * AmneziaVPN share links and subscription payloads.
 *
 * Amnezia exports a server (or a whole subscription) as a `vpn://` string:
 * URL-safe Base64 of a Qt `qCompress`ed JSON document. The document either is a
 * single config, or an object with a `containers` array where every protocol
 * keeps its client config in `last_config` (a JSON object, or a JSON string
 * with a `config` field).
 *
 * The decoding mirrors `Parser::vpnLink` from the desktop/Throne subscription
 * parser: standard Base64 first, then URL-safe Base64, then an optional
 * 4-byte size header + zlib stream (`qUncompress`). Premium keys (`auth_data`
 * without containers) are detected, but their configs are issued by Amnezia's
 * gateway and are not present in the key itself.
 */
object AmneziaFmt {

    private const val VPN_SCHEME = "vpn://"

    /** Cap from SubscriptionParser.cpp, protects against decompression bombs. */
    private const val MAX_VPN_PAYLOAD = 4 * 1024 * 1024

    /** One parsed profile and, for Xray containers, the raw config saved with it. */
    data class ParsedProfile(
        val profile: ProfileItem,
        val rawConfig: String? = null,
    )

    /**
     * Result of parsing one Amnezia payload.
     *
     * [premiumKey] is set when the payload is an Amnezia Premium subscription
     * key (`api_config` + `auth_data`) that carries no server configs.
     */
    data class ParseResult(
        val profiles: List<ParsedProfile> = emptyList(),
        val title: String? = null,
        val premiumKey: Boolean = false,
    )

    private data class ContainerEntry(
        val config: String,
        val containerType: String,
        val protocolName: String,
        val isWireGuard: Boolean,
    )

    /** True when [text] starts with a `vpn://` share link. */
    fun isVpnKey(text: String?): Boolean =
        text?.trimStart()?.startsWith(VPN_SCHEME, ignoreCase = true) == true

    /** True when [text] is an Amnezia Premium key without embedded server configs. */
    fun isPremiumKey(text: String?): Boolean {
        val result = try {
            parse(text)
        } catch (e: Exception) {
            Log.e(AppConfig.TAG, "Failed to inspect Amnezia key", e)
            return false
        }
        return result.premiumKey
    }

    /**
     * Parses a `vpn://` link, a Base64/compressed Amnezia payload, a `containers`
     * JSON document, or a newline-separated list of `vpn://` links.
     *
     * Returns an empty result for anything that is not an Amnezia payload, so
     * callers can fall back to the regular subscription parsers.
     */
    fun parse(text: String?): ParseResult {
        val source = text?.trim()?.trimStart('\uFEFF') ?: return ParseResult()
        if (source.isEmpty()) return ParseResult()

        // A subscription body can contain several keys, one per line, mixed
        // with comments (`#profile-title: ...`). This has to be checked before
        // the single-key branch: the whole body also starts with `vpn://`.
        val lines = source.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val vpnLines = lines.filter { it.startsWith(VPN_SCHEME, ignoreCase = true) }
        val onlyKeysAndComments = vpnLines.isNotEmpty() && lines.all {
            it.startsWith(VPN_SCHEME, ignoreCase = true) || it.startsWith("#") || it.startsWith("//")
        }
        if (onlyKeysAndComments && lines.size > 1) {
            val profiles = mutableListOf<ParsedProfile>()
            var title: String? = null
            var premium = false
            for (line in vpnLines) {
                val result = parseVpnLink(line)
                if (title.isNullOrBlank()) title = result.title
                premium = premium || result.premiumKey
                profiles += result.profiles
            }
            return ParseResult(profiles, title, premiumKey = premium)
        }

        if (isVpnKey(source) && lines.size == 1) {
            return parseVpnLink(source)
        }

        if (looksLikeAmneziaObject(source)) {
            parseJsonPayload(source)?.let { return it }
        }

        // A bare Base64 blob (a subscription body that only contains the key).
        if (!source.contains("://") && !source.contains("[Interface]", ignoreCase = true)) {
            decodeBase64(source)?.let { decoded ->
                val payload = uncompressVpnPayload(decoded) ?: decoded
                val payloadText = String(payload, Charsets.UTF_8).trim()
                if (isVpnKey(payloadText)) return parseVpnLink(payloadText)
                if (looksLikeAmneziaObject(payloadText)) {
                    parseJsonPayload(payloadText)?.let { return it }
                }
            }
        }

        return ParseResult()
    }

    /** Decoded content of one `vpn://` link. */
    data class DecodedVpnKey(
        val text: String,
        val nameHint: String = "",
    )

    /**
     * Decodes a `vpn://` link without interpreting its JSON. Used by the
     * gateway client, which receives a `vpn://` config in an API response.
     */
    fun decodeVpnKey(link: String): DecodedVpnKey? {
        if (!isVpnKey(link)) return null
        var raw = link.trim().substring(VPN_SCHEME.length)
        var fragmentName = ""
        val fragment = raw.indexOf('#')
        if (fragment != -1) {
            fragmentName = Utils.decodeURIComponent(raw.substring(fragment + 1)).trim()
            raw = raw.substring(0, fragment)
        }

        raw = raw.replace(Regex("\\s"), "")
        val decoded = decodeBase64(raw) ?: return null
        val payload = uncompressVpnPayload(decoded) ?: decoded
        val text = String(payload, Charsets.UTF_8).trim()
        if (text.isEmpty()) return null
        return DecodedVpnKey(text, fragmentName)
    }

    /** Parses an already decompressed Amnezia payload document. */
    fun parseDecodedPayload(text: String, nameHint: String = ""): ParseResult =
        parsePayloadText(text, nameHint)

    /** Parses one `vpn://` link. */
    fun parseVpnLink(link: String): ParseResult {
        val decoded = decodeVpnKey(link) ?: return ParseResult()
        return parsePayloadText(decoded.text, decoded.nameHint)
    }

    /**
     * Parses an already decompressed payload. [nameHint] comes from the
     * `#fragment` of the link and wins over the document's own name.
     */
    private fun parsePayloadText(text: String, nameHint: String = ""): ParseResult {
        val trimmed = text.trim()
        if (trimmed.startsWith("{")) {
            parseJsonPayload(trimmed, nameHint)?.let { return it }
        }

        // A vpn:// export may hold a bare WireGuard/AmneziaWG config.
        val single = parseInnerConfig(trimmed, nameHint.ifBlank { "Amnezia" }, "")
        return if (single != null) {
            ParseResult(listOf(single), nameHint.ifBlank { single.profile.remarks })
        } else {
            ParseResult()
        }
    }

    /** A top-level document that is an Amnezia export, not a plain Xray config. */
    private fun looksLikeAmneziaObject(text: String): Boolean {
        if (!text.startsWith("{")) return false
        return try {
            val json = JSONObject(text)
            json.has("containers") || json.has("api_config") || json.has("auth_data") ||
                    json.has("last_config") || json.has("config")
        } catch (_: Exception) {
            false
        }
    }

    private fun parseJsonPayload(text: String, nameHint: String = ""): ParseResult? {
        val json = try {
            JSONObject(text)
        } catch (e: Exception) {
            return null
        }

        val title = pickTitle(json, nameHint)

        val containers = json.optJSONArray("containers")
        if (containers != null) {
            val entries = collectContainerEntries(containers)
            if (entries.isNotEmpty()) {
                val profiles = buildProfiles(entries, title.ifBlank { "Amnezia" })
                if (profiles.isNotEmpty()) return ParseResult(profiles, title)
            }
        }

        // Single protocol document / gateway config: the value may be the
        // nested config itself or a JSON string with a `config` field.
        val lastConfig = json.opt("last_config")
        if (lastConfig != null) {
            extractConfigText(lastConfig)?.let { config ->
                val entries = listOf(
                    ContainerEntry(
                        config = config,
                        containerType = json.optString("container"),
                        protocolName = "",
                        isWireGuard = hasWireGuardSections(config),
                    )
                )
                val profiles = buildProfiles(entries, title.ifBlank { "Amnezia" })
                if (profiles.isNotEmpty()) return ParseResult(profiles, title)
            }
        }

        json.optString("config").takeIf { it.isNotBlank() }?.let { config ->
            val single = parseInnerConfig(config, title.ifBlank { "Amnezia" }, "")
            if (single != null) return ParseResult(listOf(single), title)
        }

        // The payload itself may be an Xray config document.
        if (json.has("outbounds")) {
            val single = parseXrayConfig(text, title.ifBlank { "Amnezia" })
            if (single != null) return ParseResult(listOf(single), title)
        }

        val premium = json.has("api_config") || json.has("auth_data")
        if (premium) {
            Log.i(AppConfig.TAG, "Amnezia Premium key detected: ${title.ifBlank { "Amnezia Premium" }}")
            return ParseResult(emptyList(), title, premiumKey = true)
        }

        return null
    }

    private fun pickTitle(json: JSONObject, nameHint: String): String {
        if (nameHint.isNotBlank()) return nameHint
        json.optString("description").trim().takeIf { it.isNotEmpty() }?.let { return it }
        json.optString("name").trim().takeIf { it.isNotEmpty() }?.let { return it }
        return ""
    }

    /**
     * Walks `containers` like Parser::vpnLink: every key except `container` is
     * a protocol object whose `last_config` carries the client config.
     */
    private fun collectContainerEntries(containers: JSONArray): List<ContainerEntry> {
        val entries = mutableListOf<ContainerEntry>()
        for (i in 0 until containers.length()) {
            val container = containers.optJSONObject(i) ?: continue
            val containerType = container.optString("container").trim()
            val keys = container.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key == "container") continue
                val protocol = container.optJSONObject(key) ?: continue
                var config = extractConfigText(protocol.opt("last_config"), protocol).orEmpty()
                if (config.isBlank()) {
                    // Older exports keep the fields next to `last_config`.
                    config = buildWireGuardConfig(protocol.optJSONObject("last_config"), protocol)
                        ?: buildWireGuardConfig(protocol, null).orEmpty()
                }
                if (config.isBlank()) continue
                entries += ContainerEntry(
                    config = config,
                    containerType = containerType,
                    protocolName = key,
                    isWireGuard = hasWireGuardSections(config),
                )
            }
        }
        return entries
    }

    /**
     * `last_config` is either a JSON object with a `config` string, or a JSON
     * string that is either the config itself or an object with `config`.
     */
    private fun extractConfigText(value: Any?, parent: JSONObject? = null): String? {
        return when (value) {
            null, JSONObject.NULL -> null
            is String -> {
                val trimmed = value.trim()
                if (trimmed.startsWith("{")) {
                    try {
                        val obj = JSONObject(trimmed)
                        val nested = obj.optString("config")
                        if (nested.isNotBlank()) return nested
                        // Field-based client config without a native config string.
                        buildWireGuardConfig(obj, parent)?.let { return it }
                    } catch (_: Exception) {
                        // Not JSON: the string itself is the config.
                    }
                }
                trimmed.ifBlank { null }
            }

            is JSONObject -> {
                value.optString("config").ifBlank { null }
                    ?: buildWireGuardConfig(value, parent)
            }

            else -> null
        }
    }

    /** Builds a WireGuard/AmneziaWG INI from the field-based client config. */
    private fun buildWireGuardConfig(config: JSONObject?, parent: JSONObject?): String? {
        val source = config ?: parent ?: return null
        fun pick(key: String): String = source.optString(key).ifBlank {
            parent?.optString(key).orEmpty()
        }

        val privateKey = pick("clientPrivKey").ifBlank { pick("privateKey") }
        val publicKey = pick("serverPubKey").ifBlank { pick("publicKey") }
        val host = pick("hostName").ifBlank { pick("cascadeEndpoint") }
        val port = pick("port")
        if (privateKey.isBlank() || publicKey.isBlank() || host.isBlank()) return null

        val address = pick("clientIp").ifBlank {
            val allowed = source.optJSONArray("allowedIps")
            if (allowed != null && allowed.length() > 0) allowed.optString(0) else ""
        }

        val sb = StringBuilder()
        sb.appendLine("[Interface]")
        sb.appendLine("PrivateKey = $privateKey")
        if (address.isNotBlank()) sb.appendLine("Address = $address")
        pick("dns").takeIf { it.isNotBlank() }?.let { sb.appendLine("DNS = $it") }
        pick("mtu").takeIf { it.isNotBlank() }?.let { sb.appendLine("MTU = $it") }

        appendAwgValue(sb, "Jc", source, parent, "junkPacketCount", "jc")
        appendAwgValue(sb, "Jmin", source, parent, "junkPacketMinSize", "jmin")
        appendAwgValue(sb, "Jmax", source, parent, "junkPacketMaxSize", "jmax")
        appendAwgValue(sb, "S1", source, parent, "initPacketJunkSize", "s1")
        appendAwgValue(sb, "S2", source, parent, "responsePacketJunkSize", "s2")
        appendAwgValue(sb, "S3", source, parent, "cookieReplyPacketJunkSize", "s3")
        appendAwgValue(sb, "S4", source, parent, "transportPacketJunkSize", "s4")
        appendAwgValue(sb, "H1", source, parent, "initPacketMagicHeader", "h1")
        appendAwgValue(sb, "H2", source, parent, "responsePacketMagicHeader", "h2")
        appendAwgValue(sb, "H3", source, parent, "underloadPacketMagicHeader", "h3")
        appendAwgValue(sb, "H4", source, parent, "transportPacketMagicHeader", "h4")
        appendAwgValue(sb, "I1", source, parent, "i1")
        appendAwgValue(sb, "I2", source, parent, "i2")
        appendAwgValue(sb, "I3", source, parent, "i3")
        appendAwgValue(sb, "I4", source, parent, "i4")
        appendAwgValue(sb, "I5", source, parent, "i5")
        appendAwgValue(sb, "HeaderProtectionKey", source, parent, "headerProtectionKey")
        appendAwgValue(sb, "ContentPaddingAddition", source, parent, "contentPaddingAddition")
        appendAwgValue(sb, "RekeyAfterTime", source, parent, "rekeyAfterTime")
        appendAwgValue(sb, "RekeyTimeout", source, parent, "rekeyTimeout")
        appendAwgValue(sb, "RejectAfterTime", source, parent, "rejectAfterTime")
        appendAwgValue(sb, "KeepaliveTimeout", source, parent, "keepaliveTimeout")
        appendAwgValue(sb, "MaxHandshakeAttempts", source, parent, "maxHandshakeAttempts")
        appendAwgValue(sb, "RandomTrailers", source, parent, "randomTrailers")
        appendAwgValue(sb, "DisableCookies", source, parent, "disableCookies")

        sb.appendLine()
        sb.appendLine("[Peer]")
        sb.appendLine("PublicKey = $publicKey")
        pick("pskKey").takeIf { it.isNotBlank() }?.let { sb.appendLine("PresharedKey = $it") }
        sb.appendLine("Endpoint = $host:$port")
        sb.appendLine("AllowedIPs = 0.0.0.0/0, ::/0")
        pick("persistentKeepAlive").takeIf { it.isNotBlank() }?.let {
            sb.appendLine("PersistentKeepalive = $it")
        }
        return sb.toString()
    }

    private fun appendAwgValue(
        sb: StringBuilder,
        key: String,
        source: JSONObject,
        parent: JSONObject?,
        vararg sourceKeys: String,
    ) {
        val value = sourceKeys.firstNotNullOfOrNull { sourceKey ->
            source.optString(sourceKey).takeIf { it.isNotBlank() }
        } ?: sourceKeys.firstNotNullOfOrNull { sourceKey ->
            parent?.optString(sourceKey)?.takeIf { it.isNotBlank() }
        }
        if (!value.isNullOrBlank()) sb.appendLine("$key = $value")
    }

    private fun buildProfiles(entries: List<ContainerEntry>, baseName: String): List<ParsedProfile> {
        val result = mutableListOf<ParsedProfile>()
        val usedNames = mutableSetOf<String>()

        entries.forEach { entry ->
            var label = entry.protocolName.ifBlank { entry.containerType }
            label = label.removePrefix("amnezia-")
            var name = baseName
            if (entries.size > 1 && label.isNotBlank()) {
                name = "$baseName ($label)"
            } else if (name.isBlank()) {
                name = label.ifBlank { "Amnezia" }
            }
            name = uniqueName(name, usedNames)

            val profile = parseInnerConfig(entry.config, name, entry.containerType) ?: return@forEach
            profile.profile.remarks = name
            result += profile
        }
        return result
    }

    private fun uniqueName(name: String, used: MutableSet<String>): String {
        val base = name.ifBlank { "Amnezia" }
        if (used.add(base)) return base
        var index = 2
        while (!used.add("$base #$index")) index++
        return "$base #$index"
    }

    private fun parseInnerConfig(text: String, name: String, containerType: String): ParsedProfile? {
        val source = text.trim()
        if (source.isEmpty()) return null

        parseLink(source)?.let { profile ->
            profile.remarks = name
            return ParsedProfile(profile)
        }

        if (source.startsWith("{")) {
            parseXrayConfig(source, name)?.let { return it }

            try {
                val obj = JSONObject(source)
                val config = obj.optString("config")
                if (config.isNotBlank()) return parseInnerConfig(config, name, containerType)
                buildWireGuardConfig(obj, null)?.let { conf ->
                    return parseInnerConfig(conf, name, containerType)
                }
            } catch (_: Exception) {
                // Not a JSON object.
            }
        }

        if (hasWireGuardSections(source)) {
            val isAwg = hasAmneziaMarker(source) ||
                    containerType.contains("awg", ignoreCase = true)
            val profile = if (isAwg) {
                AmneziaWgFmt.parseAwgConfFile(source)
            } else {
                WireguardFmt.parseWireguardConfFile(source)
            }
            profile.remarks = name
            return ParsedProfile(profile)
        }

        return null
    }

    private fun parseLink(source: String): ProfileItem? = when {
        source.startsWith(EConfigType.VLESS.protocolScheme) -> VlessFmt.parse(source)
        source.startsWith(EConfigType.VMESS.protocolScheme) -> VmessFmt.parse(source)
        source.startsWith(EConfigType.SHADOWSOCKS.protocolScheme) -> ShadowsocksFmt.parse(source)
        source.startsWith(EConfigType.TROJAN.protocolScheme) -> TrojanFmt.parse(source)
        source.startsWith(EConfigType.SOCKS.protocolScheme) -> SocksFmt.parse(source)
        source.startsWith(EConfigType.WIREGUARD.protocolScheme) -> WireguardFmt.parse(source)
        source.startsWith(EConfigType.HYSTERIA2.protocolScheme) -> Hysteria2Fmt.parse(source)
        source.startsWith(AppConfig.AMNEZIAWG) || source.startsWith(AppConfig.AWG) ->
            AmneziaWgFmt.parse(source)

        else -> null
    }

    private fun parseXrayConfig(source: String, name: String): ParsedProfile? {
        return try {
            val profile = CustomFmt.parse(source)
            profile.remarks = name
            ParsedProfile(profile, source)
        } catch (e: Exception) {
            Log.e(AppConfig.TAG, "Failed to parse Amnezia Xray config", e)
            null
        }
    }

    private fun hasWireGuardSections(text: String): Boolean =
        text.contains("[Interface]", ignoreCase = true) && text.contains("[Peer]", ignoreCase = true)

    private fun hasAmneziaMarker(text: String): Boolean =
        text.contains(
            Regex(
                "(?im)^\\s*(jc|jmin|jmax|s1|s2|s3|s4|h1|h2|h3|h4|i1|i2|i3|i4|i5|" +
                    "headerprotectionkey|contentpaddingaddition|rekeyaftertime|rekeytimeout|" +
                    "rejectaftertime|keepalivetimeout|maxhandshakeattempts|randomtrailers|" +
                    "disablecookies)\\s*="
            )
        )

    /** Standard Base64 first, then URL-safe, with or without padding. */
    private fun decodeBase64(value: String): ByteArray? {
        val cleaned = value.replace(Regex("\\s"), "")
        if (cleaned.isEmpty()) return null
        val decoders = listOf(Base64.getDecoder(), Base64.getUrlDecoder())
        for (decoder in decoders) {
            try {
                val decoded = decoder.decode(cleaned)
                if (decoded.isNotEmpty()) return decoded
            } catch (_: IllegalArgumentException) {
                // Try the next alphabet.
            }
        }
        return null
    }

    /**
     * `uncompressVpnPayload` (SubscriptionParser.cpp): a 4-byte big-endian
     * uncompressed size, then a zlib stream. Older Premium keys put a
     * signature (`00 00 00 ff`) in the size field, so the size is not trusted.
     */
    private fun uncompressVpnPayload(data: ByteArray): ByteArray? {
        if (data.size < 6) return null
        val expected = ((data[0].toLong() and 0xFF) shl 24) or
                ((data[1].toLong() and 0xFF) shl 16) or
                ((data[2].toLong() and 0xFF) shl 8) or
                (data[3].toLong() and 0xFF)
        val cmf = data[4].toInt() and 0xFF
        val flg = data[5].toInt() and 0xFF
        if (expected == 0L || expected > MAX_VPN_PAYLOAD || (cmf and 0x0F) != 8 ||
            ((cmf shl 8) or flg) % 31 != 0
        ) {
            return null
        }

        val inflater = Inflater()
        return try {
            inflater.setInput(data, 4, data.size - 4)
            val out = ByteArrayOutputStream(minOf(expected, 1L shl 20).toInt())
            val buffer = ByteArray(64 * 1024)
            while (!inflater.finished()) {
                val n = inflater.inflate(buffer)
                if (n == 0) {
                    // No progress and the stream has not ended: truncated or
                    // not a zlib stream at all.
                    if (!inflater.finished()) return null
                    break
                }
                out.write(buffer, 0, n)
                if (out.size() > MAX_VPN_PAYLOAD) return null
            }
            out.toByteArray().takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            null
        } finally {
            inflater.end()
        }
    }
}
