package com.v2ray.ang.handler

import android.text.TextUtils
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.IPAPIInfo
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Country / IP detection through the user-configured API.
 *
 * The endpoint is a URL template. Two families are supported:
 *  - JSON APIs queried per host: `{ip}` in the template is replaced with the target address
 *    (see [AppConfig.GEO_API_PRESETS] for ready-made examples);
 *  - client-only endpoints such as Cloudflare trace (`/cdn-cgi/trace`, plain-text `key=value`
 *    lines) or JSON services without a placeholder. Those can describe only the current client,
 *    so per-profile lookups fall back to the built-in per-host template.
 *
 * Responses are parsed liberally: top-level and nested JSON fields, Cloudflare trace, and plain
 * two-letter answers are all understood. Successful results are cached in memory for a few hours,
 * so "check locations" does not hammer the API when several profiles share a host.
 */
object GeoManager {

    /** Result of a geo lookup. */
    data class GeoInfo(
        val ip: String?,
        val countryCode: String?,
        val country: String?
    )

    private data class Cached(val time: Long, val info: GeoInfo)

    private const val CACHE_TTL_MS = 6 * 60 * 60 * 1000L
    private const val HTTP_TIMEOUT_MS = 8000

    private val cache = ConcurrentHashMap<String, Cached>()
    private val countryNames = ConcurrentHashMap<String, String>()

    /** The user-configured lookup URL, or the built-in default. */
    fun geoApiUrl(): String =
        MmkvManager.decodeSettingsString(AppConfig.PREF_GEO_API_URL)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: AppConfig.GEO_API_URL

    /** True when the configured template can be pointed at an arbitrary host. */
    fun supportsTarget(): Boolean = geoApiUrl().contains("{ip}", ignoreCase = true)

    /** True when the configured endpoint can only answer about the current client. */
    fun isClientOnlyApi(): Boolean = !supportsTarget()

    /** Two-letter region code of a server address, or null when the lookup failed. */
    fun lookupCountryCode(target: String?, allowBuiltinFallback: Boolean = false): String? =
        lookup(target, allowBuiltinFallback)?.countryCode

    /**
     * Full geo lookup of a host/IP, or of the client itself when [target] is blank.
     *
     * @param target host or IP; null/blank means "current connection"
     * @param allowBuiltinFallback for per-profile lookups with a client-only API: query the
     *        built-in per-host API instead of returning null
     */
    fun lookup(target: String?, allowBuiltinFallback: Boolean = false): GeoInfo? {
        val host = target?.trim()?.takeIf { it.isNotEmpty() }
        val configured = geoApiUrl()
        val key = "${host.orEmpty().lowercase()}|$configured|$allowBuiltinFallback"

        cache[key]?.let { cached ->
            if (System.currentTimeMillis() - cached.time < CACHE_TTL_MS) return cached.info
            cache.remove(key)
        }

        val info = performLookup(host, configured, allowBuiltinFallback) ?: return null
        cache[key] = Cached(System.currentTimeMillis(), info)
        return info
    }

    private fun performLookup(
        host: String?,
        configured: String,
        allowBuiltinFallback: Boolean
    ): GeoInfo? {
        // Geo databases key on IP addresses. Share links usually contain a domain, and services
        // such as ipwho.is answer 404 for a domain, so resolve it first (the first address is
        // enough for a country lookup).
        val resolvedHost = if (host == null || Utils.isPureIpAddress(host)) {
            host
        } else {
            HttpUtil.resolveHostToIP(host)?.firstOrNull() ?: host
        }

        val urls = mutableListOf<String>()

        if (resolvedHost == null) {
            // Client address: a per-host template can usually answer about the caller when the
            // placeholder is empty (ip-api.com and friends do), then Cloudflare trace is a
            // dependable plain-text fallback.
            urls += configured.replace("{ip}", "", ignoreCase = true)
            if (!configured.contains("cdn-cgi/trace", ignoreCase = true)) {
                urls += AppConfig.CLOUDFLARE_TRACE_URL
            }
        } else {
            val encoded = HttpUtil.toIdnDomain(resolvedHost)
            if (configured.contains("{ip}", ignoreCase = true)) {
                urls += configured.replace("{ip}", encoded, ignoreCase = true)
            } else if (allowBuiltinFallback) {
                // Cloudflare trace (or any other client-only endpoint) cannot know where a remote
                // host is. Use the stock per-host API instead of silently reporting our own country.
                urls += AppConfig.GEO_API_URL.replace("{ip}", encoded, ignoreCase = true)
            }
            // Last resort if the custom API is down.
            urls += AppConfig.GEO_API_URL.replace("{ip}", encoded, ignoreCase = true)
        }

        for (url in urls.distinct()) {
            val content = fetch(url) ?: continue
            val parsed = parseResponse(content) ?: continue
            val code = parsed.countryCode ?: countryNameToCode(parsed.country)
            if (code == null) continue
            return GeoInfo(
                ip = parsed.ip ?: resolvedHost,
                countryCode = normalizeCode(code),
                country = parsed.country
            )
        }
        return null
    }

    /**
     * HTTP GET with two attempts: through the local proxy when the core is running, then
     * directly. Geo lookup is metadata, and it must keep working when the VPN is off - the old
     * code always used the configured proxy port, so every lookup failed while disconnected.
     */
    private fun fetch(url: String): String? {
        val proxyPort = try {
            if (V2RayServiceManager.isRunning()) SettingsManager.getHttpPort() else 0
        } catch (e: Exception) {
            0
        }

        return try {
            val throughProxy = HttpUtil.getUrlContent(url, HTTP_TIMEOUT_MS, proxyPort)
            if (!throughProxy.isNullOrBlank() || proxyPort == 0) {
                throughProxy
            } else {
                HttpUtil.getUrlContent(url, HTTP_TIMEOUT_MS, 0)
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Geo request failed: $url", e)
            try {
                if (proxyPort != 0) HttpUtil.getUrlContent(url, HTTP_TIMEOUT_MS, 0) else null
            } catch (_: Exception) {
                null
            }
        }
    }

    /**
     * Parses a geo API response. Cloudflare trace ("loc=DE"), arbitrary JSON (including nested
     * objects) and plain two-letter answers are handled.
     */
    fun parseResponse(content: String): GeoInfo? {
        val trimmed = content.trim().removePrefix("\uFEFF")
        if (trimmed.isEmpty()) return null

        // Cloudflare trace: plain text lines like "loc=DE" / "ip=1.2.3.4"
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[") &&
            (trimmed.contains("loc=") || trimmed.contains("ip=")) &&
            trimmed.contains('=')
        ) {
            val map = trimmed.lines()
                .mapNotNull { line ->
                    val idx = line.indexOf('=')
                    if (idx > 0) {
                        line.substring(0, idx).trim().lowercase() to line.substring(idx + 1).trim()
                    } else {
                        null
                    }
                }
                .toMap()
            val code = map["loc"] ?: map["location"] ?: map["country"]
            return GeoInfo(
                ip = map["ip"] ?: map["clientip"],
                countryCode = normalizeCode(code),
                country = null
            )
        }

        // Plain answer, e.g. "US" from ip-api.com/line/{ip}?fields=countryCode
        val plain = trimmed.lineSequence().firstOrNull()?.trim().orEmpty()
        if (plain.matches(Regex("^[A-Za-z]{2}$"))) {
            return GeoInfo(ip = null, countryCode = plain.uppercase(), country = null)
        }

        // JSON APIs. Some services return an array (for example a batch lookup); use the first row.
        val root = try {
            JsonUtil.fromJson(trimmed, Any::class.java)
        } catch (e: Exception) {
            null
        } ?: return null
        @Suppress("UNCHECKED_CAST")
        val map = when (root) {
            is Map<*, *> -> root
            is List<*> -> root.firstOrNull() as? Map<*, *>
            else -> null
        } ?: return null

        val flattened = LinkedHashMap<String, String>()
        fun walk(value: Any?, depth: Int) {
            if (depth > 6) return
            when (value) {
                is Map<*, *> -> value.forEach { (k, v) ->
                    if (k is String) {
                        val key = normalizeKey(k)
                        if (v is String) {
                            if (v.isNotBlank() && !v.equals("null", true)) {
                                flattened.putIfAbsent(key, v)
                            }
                        } else {
                            walk(v, depth + 1)
                        }
                    }
                }

                is List<*> -> value.forEach { walk(it, depth + 1) }
            }
        }
        walk(map, 0)

        fun first(vararg keys: String): String? {
            for (key in keys) {
                flattened[normalizeKey(key)]?.let { return it }
            }
            return null
        }

        var code = first(
            "countryCode", "country_code", "countryCode2", "countryIso", "country_iso",
            "isoCode", "iso_code", "locationCountryCode", "location.country_code",
            "cc", "loc"
        )
        if (!isCountryCode(code)) {
            val country = first("country", "country_name", "countryName", "location.country")
            code = when {
                isCountryCode(country) -> country
                else -> null
            }
        }

        val country = first("country", "country_name", "countryName", "location.country")
        val ip = first(
            "ip", "clientIp", "client_ip", "ip_addr", "ipAddress", "yourIp", "your_ip",
            "query", "queryIp", "location.ip"
        )

        return GeoInfo(
            ip = ip,
            countryCode = normalizeCode(code),
            country = country
        )
    }

    private fun normalizeKey(key: String): String =
        key.lowercase(Locale.ROOT).replace("_", "").replace("-", "").replace(".", "")

    private fun isCountryCode(value: String?): Boolean =
        value != null && value.trim().matches(Regex("^[A-Za-z]{2}$"))

    private fun normalizeCode(value: String?): String? {
        val code = value?.trim()?.uppercase(Locale.ROOT) ?: return null
        if (!code.matches(Regex("^[A-Z]{2}$"))) return null
        // Common aliases that appear in some geo databases: flag emoji need an ISO code.
        return when (code) {
            "UK" -> "GB"
            "EL" -> "GR"
            else -> code
        }
    }

    /** Maps an English/localised country name to its ISO code, with a memo. */
    private fun countryNameToCode(name: String?): String? {
        val clean = name?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (isCountryCode(clean)) return clean

        countryNames[clean.lowercase(Locale.ROOT)]?.let { return it }

        for (code in Locale.getISOCountries()) {
            val locale = Locale.Builder().setRegion(code).build()
            val english = locale.getDisplayCountry(Locale.ENGLISH)
            val localised = locale.getDisplayCountry()
            if (clean.equals(english, true) || clean.equals(localised, true)) {
                countryNames[clean.lowercase(Locale.ROOT)] = code
                return code
            }
        }
        return null
    }

    /**
     * Information about the client's own IP and location, formatted for display.
     * Uses the new geo API first, then the legacy [AppConfig.PREF_IP_API_URL].
     */
    fun getRemoteIPInfo(): String {
        val info = lookup(null)
        if (info != null) {
            return "(${info.countryCode ?: "unknown"}) ${info.ip ?: "unknown"}"
        }

        // Legacy ip-api style endpoint, when the user set one explicitly.
        val legacyUrl = MmkvManager.decodeSettingsString(AppConfig.PREF_IP_API_URL)
        if (!legacyUrl.isNullOrBlank()) {
            try {
                val proxyPort = if (V2RayServiceManager.isRunning()) {
                    SettingsManager.getHttpPort()
                } else {
                    0
                }
                val content = HttpUtil.getUrlContent(legacyUrl, 5000, proxyPort)
                if (!content.isNullOrBlank()) {
                    val parsed = parseResponse(content) ?: parseLegacy(content)
                    if (parsed != null) {
                        return "(${parsed.countryCode ?: "unknown"}) ${parsed.ip ?: "unknown"}"
                    }
                }
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Legacy IP API failed", e)
            }
        }

        return "(unknown) unknown"
    }

    /** Parses the legacy IPAPIInfo JSON shape. */
    private fun parseLegacy(content: String): GeoInfo? {
        val ipInfo = JsonUtil.fromJson(content, IPAPIInfo::class.java) ?: return null
        val ip = listOf(ipInfo.ip, ipInfo.clientIp, ipInfo.ip_addr, ipInfo.query)
            .firstOrNull { !it.isNullOrBlank() }
        val country = listOf(
            ipInfo.country_code,
            ipInfo.country,
            ipInfo.countryCode,
            ipInfo.location?.country_code
        ).firstOrNull { !it.isNullOrBlank() }
        return GeoInfo(
            ip = ip,
            countryCode = normalizeCode(country),
            country = null
        )
    }
}
