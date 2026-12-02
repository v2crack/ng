package com.v2ray.ang.handler

import com.v2ray.ang.AppConfig
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.LogUtil
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Whois lookup with an MMKV cache.
 *
 * The classic whois protocol (TCP port 43) is followed through IANA referrals; when port 43 is
 * blocked by the network, RDAP (HTTPS) is used as a fallback. Results are cached per query so
 * repeated opens and the multi-whois batch do not re-query the registries.
 */
object WhoisManager {

    data class WhoisResult(
        val query: String,
        val text: String,
        val time: Long,
        val fromCache: Boolean
    )

    private const val CONNECT_TIMEOUT_MS = 5000
    private const val READ_TIMEOUT_MS = 8000
    private const val MAX_REFERRALS = 4
    private const val MAX_RESPONSE_BYTES = 256 * 1024
    private const val IANA_SERVER = "whois.iana.org"
    private const val RDAP_BOOTSTRAP_URL = "https://data.iana.org/rdap/dns.json"
    private const val BOOTSTRAP_CACHE_KEY = "whois_rdap_bootstrap"
    private const val BOOTSTRAP_CACHE_TIME_KEY = "whois_rdap_bootstrap_time"
    private const val BOOTSTRAP_TTL_MS = 24L * 60 * 60 * 1000

    /**
     * Appended to an IANA TLD record when the registry cannot be asked: it explains why the
     * dialog shows only zone information instead of the domain registration.
     */
    private const val NO_RDAP_NOTE =
        "\n\n% No registration data: the registry does not answer WHOIS and its RDAP service is unreachable."

    /** vCard fields worth showing: name, kind, address, phone, e-mail. */
    private val VCARD_FIELDS = setOf("fn", "org", "adr", "tel", "email", "role", "title")

    /**
     * Bumped whenever the lookup result can change. Old entries were produced by a
     * parser that mistook an empty `whois:` value for the next line's key (which is
     * how .pro answers looked), so they must not be served again.
     */
    private const val CACHE_VERSION = "v3:"

    /** Storage keys. */
    private fun normalizeQuery(query: String): String =
        HttpUtil.toIdnDomain(query.trim().lowercase()).trimEnd('.')

    private fun cacheKey(query: String) =
        AppConfig.CACHE_WHOIS_PREFIX + CACHE_VERSION + normalizeQuery(query)

    /** Returns the cached result for [query], or null. */
    fun getCached(query: String): WhoisResult? {
        if (query.isBlank()) return null
        val raw = MmkvManager.decodeSettingsString(cacheKey(query)) ?: return null
        return try {
            @Suppress("UNCHECKED_CAST")
            val map = JsonUtil.fromJson(raw, Map::class.java) as? Map<String, Any?> ?: return null
            WhoisResult(
                query = query.trim(),
                text = map["text"] as? String ?: return null,
                time = (map["time"] as? Double)?.toLong() ?: (map["time"] as? Long) ?: 0L,
                fromCache = true
            )
        } catch (e: Exception) {
            null
        }
    }

    /** True when a whois result for [query] is cached. */
    fun isCached(query: String): Boolean = getCached(query) != null

    /**
     * Whois for an IP address or domain, served from the cache when available.
     *
     * @param query address or domain
     * @param refresh true re-queries even when a cached result exists
     */
    fun whois(query: String, refresh: Boolean = false): WhoisResult? {
        val q = normalizeQuery(query)
        if (q.isEmpty()) return null

        if (!refresh) {
            getCached(q)?.let { return it.copy(fromCache = true) }
        }

        return try {
            val text = lookup(q)
            if (text.isNullOrBlank()) return null
            val result = WhoisResult(
                query = query.trim(),
                text = text,
                time = System.currentTimeMillis(),
                fromCache = false
            )
            // Do not cache TLD stubs: they describe the zone, not the server address, and would
            // keep hiding the real answer from later lookups.
            if (isCacheable(q, text)) {
                MmkvManager.encodeSettings(
                    cacheKey(q),
                    JsonUtil.toJson(mapOf("text" to text, "time" to result.time))
                )
            }
            result
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Whois failed for $q", e)
            null
        }
    }

    private fun isCacheable(query: String, text: String): Boolean =
        isIpAddress(query) || text.startsWith("% RDAP") || looksUseful(text, query)

    /** Clears every cached whois entry by forgetting the keys we know about. */
    fun clearCache(queries: Collection<String>) {
        queries.forEach { MmkvManager.encodeSettings(cacheKey(it), null as String?) }
    }

    // -----------------------------------------------------------------------------------------
    // Whois protocol (TCP 43) with referral following
    // -----------------------------------------------------------------------------------------

    private fun lookup(query: String): String? {
        // IANA knows about every TLD; ARIN is the entry point for IP addresses (and refers to the
        // responsible RIR). Querying IANA with an IP usually just returns an empty answer.
        val isIp = isIpAddress(query)
        var server = if (isIp) "whois.arin.net" else IANA_SERVER
        var q = query
        var last = ""
        val visited = mutableSetOf<String>()

        repeat(MAX_REFERRALS) {
            visited += server
            val response = queryServer(server, q)
            if (response.isNullOrBlank()) {
                // Port 43 unreachable: fall back to RDAP over HTTPS.
                return rdapLookup(query) ?: last.ifBlank { null }
            }
            last = response

            val referral = findReferral(response, query)
            if (referral == null || referral.first in visited) {
                // IANA describes the TLD, not the queried domain, and some TLDs (e.g. .pro)
                // publish an empty `whois:` field. Without a registry to ask, the answer is
                // useless, so ask RDAP instead of returning the stub.
                if (server == IANA_SERVER) {
                    return rdapLookup(query) ?: (response + NO_RDAP_NOTE)
                }
                return response
            }
            server = referral.first
            q = referral.second
        }

        // Ran out of referrals: a whois answer that does not mention the query (and is not an
        // IP range description) is a stub, so prefer RDAP.
        return if (last.isNotBlank() && (isIp || looksUseful(last, query))) {
            last
        } else {
            rdapLookup(query) ?: last.ifBlank { null }
        }
    }

    private fun isIpAddress(query: String): Boolean =
        query.contains(':') || Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(query)

    /**
     * True when a whois answer actually describes the queried object. IANA's TLD records only
     * name the TLD (`domain: PRO`), never the queried domain, so a domain answer must mention it.
     */
    private fun looksUseful(response: String, query: String): Boolean =
        response.contains(query, ignoreCase = true)

    /**
     * A referral line: `whois: host`, `refer: host`, `ReferralServer: whois://host:43`,
     * `Whois Server: host` and the registry flavour `Registrar WHOIS Server: host`.
     * The colon is mandatory so a bare word in prose is not mistaken for a server.
     */
    private val REFERRAL_PATTERN = Regex(
        "(?im)^[ \\t]*(?:(?:registrar|registry|whois)[ \\t]+whois[ \\t]+server|whois[ \\t]+server|whois|referralserver|refer)[ \\t]*:[ \\t]*(?:r?whois://)?([A-Za-z0-9][A-Za-z0-9.\\-]*(?::\\d+)?)[ \\t]*$"
    )

    private fun queryServer(server: String, query: String): String? {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(server, 43), CONNECT_TIMEOUT_MS)
                socket.soTimeout = READ_TIMEOUT_MS
                socket.getOutputStream().apply {
                    write((query + "\r\n").toByteArray(Charsets.US_ASCII))
                    flush()
                }
                val sb = StringBuilder()
                BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8)).use { reader ->
                    val buf = CharArray(4096)
                    var total = 0
                    while (true) {
                        val n = reader.read(buf)
                        if (n < 0) break
                        sb.append(buf, 0, n)
                        total += n
                        if (total >= MAX_RESPONSE_BYTES) break
                    }
                }
                sb.toString()
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Whois query to $server failed", e)
            null
        }
    }

    /**
     * Finds the next referral server in a whois response, together with the query to send there
     * (ARIN needs an "n " prefix).
     *
     * `whois:`/`refer:` lines may legitimately have no value (IANA does this for some TLDs), so
     * the host must be present on the same line: the label needs its colon, the value group
     * cannot cross a line break and trailing content is not allowed. The previous pattern used
     * `\s*` (which matches newlines) and captured the next line's key, producing hosts like
     * "domain" and breaking every lookup for such a TLD.
     */
    private fun findReferral(response: String, originalQuery: String): Pair<String, String>? {
        val match = REFERRAL_PATTERN.find(response) ?: return null
        val host = match.groupValues[1].substringBefore(':').trim()
        if (host.isBlank() || host.equals(IANA_SERVER, ignoreCase = true)) return null

        val q = if (host.endsWith(".arin.net", ignoreCase = true)) {
            "n + $originalQuery"
        } else {
            originalQuery
        }
        return host to q
    }

    /** Test seam: referral host parsed from a whois response, or null. */
    internal fun referralServerForTest(response: String): String? =
        findReferral(response, "")?.first

    /** Test seam: whether a whois answer describes the queried domain. */
    internal fun isUsefulForTest(response: String, query: String): Boolean =
        looksUseful(response, query)

    // -----------------------------------------------------------------------------------------
    // RDAP fallback
    // -----------------------------------------------------------------------------------------

    /**
     * RDAP lookup over HTTPS, used when port 43 is unavailable or when the registry only
     * publishes RDAP (`.pro` is such a TLD: IANA has no whois server for it).
     *
     * The redirector `rdap.org` is tried first for IP addresses and last for domains, because
     * it is blocked on some networks that still allow the registry's own RDAP endpoint. The
     * bootstrap file at IANA maps a TLD to its registry RDAP base and is cached for a day.
     */
    private fun rdapLookup(query: String): String? {
        if (isIpAddress(query)) {
            return httpGet("https://rdap.org/ip/$query")
                ?.let { flattenRdap(it, query) }
                ?.text
        }

        // Some registries answer 400/404 for a name that is not registered itself (VPN servers are
        // often subdomains of a registered domain), so walk up the labels before giving up.
        val base = registryRdapUrl(query)
        if (base != null) {
            var name = query
            var lastError: String? = null
            while (true) {
                val answer = httpGet("${base.trimEnd('/')}/domain/$name")
                    ?.let { flattenRdap(it, query) }
                if (answer != null) {
                    if (!answer.isError && answer.text != null) {
                        return if (name == query) {
                            answer.text
                        } else {
                            "% RDAP result for $query (parent $name)\n${answer.text}"
                        }
                    }
                    lastError = answer.text
                }
                val dot = name.indexOf('.')
                if (dot < 0) break
                val parent = name.substring(dot + 1)
                if (!parent.contains('.')) break
                name = parent
            }
            lastError?.let { return it }
        }

        return httpGet("https://rdap.org/domain/$query")
            ?.let { flattenRdap(it, query) }
            ?.text
    }

    /** One HTTPS GET, through the running proxy first and directly if that fails. */
    private fun httpGet(url: String): String? {
        val proxyPort = try {
            if (V2RayServiceManager.isRunning()) SettingsManager.getHttpPort() else 0
        } catch (_: Exception) {
            0
        }
        val userAgent = "v2crackNG/${BuildConfig.VERSION_NAME}"
        try {
            return HttpUtil.getUrlContentWithUserAgentAndHeaders(url, userAgent, 10000, proxyPort).content
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "Whois HTTP via proxy $proxyPort failed for $url: ${e.message}")
        }
        if (proxyPort == 0) return null
        return try {
            HttpUtil.getUrlContentWithUserAgentAndHeaders(url, userAgent, 10000, 0).content
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "Whois HTTP direct failed for $url: ${e.message}")
            null
        }
    }

    /** Registry RDAP base URL for a domain's TLD, from the IANA bootstrap file. */
    private fun registryRdapUrl(domain: String): String? {
        val tld = domain.substringAfterLast('.', "").trim()
        if (tld.isEmpty()) return null
        val bootstrap = loadRdapBootstrap() ?: run {
            LogUtil.w(AppConfig.TAG, "Whois RDAP bootstrap missing for TLD $tld")
            return null
        }
        @Suppress("UNCHECKED_CAST")
        val services = bootstrap["services"] as? List<*> ?: return null
        for (service in services) {
            val entry = service as? List<*> ?: continue
            val tlds = entry.getOrNull(0) as? List<*> ?: continue
            if (tlds.none { (it as? String)?.equals(tld, ignoreCase = true) == true }) continue
            val urls = entry.getOrNull(1) as? List<*> ?: continue
            return urls.filterIsInstance<String>()
                .firstOrNull { it.startsWith("https://", ignoreCase = true) }
                ?: urls.filterIsInstance<String>().firstOrNull()
        }
        return null
    }

    /** IANA RDAP bootstrap document, cached in MMKV for a day. */
    private fun loadRdapBootstrap(): Map<String, Any?>? {
        val cached = MmkvManager.decodeSettingsString(BOOTSTRAP_CACHE_KEY)
        val cachedAt = MmkvManager.decodeSettingsLong(BOOTSTRAP_CACHE_TIME_KEY, 0L)
        if (!cached.isNullOrBlank() && System.currentTimeMillis() - cachedAt < BOOTSTRAP_TTL_MS) {
            parseJsonMap(cached)?.let { return it }
        }
        val fresh = httpGet(RDAP_BOOTSTRAP_URL)
        val parsed = fresh?.let { parseJsonMap(it) }
            ?: run {
                LogUtil.w(AppConfig.TAG, "Whois RDAP bootstrap unavailable, cached=${!cached.isNullOrBlank()}")
                return cached?.let { parseJsonMap(it) }
            }
        MmkvManager.encodeSettings(BOOTSTRAP_CACHE_KEY, fresh)
        MmkvManager.encodeSettings(BOOTSTRAP_CACHE_TIME_KEY, System.currentTimeMillis())
        return parsed
    }

    private fun parseJsonMap(content: String): Map<String, Any?>? {
        @Suppress("UNCHECKED_CAST")
        return JsonUtil.fromJson(content, Map::class.java) as? Map<String, Any?>
    }

    /**
     * Flattens an RDAP JSON answer into whois-like text. Error answers ("not found") still make
     * sense to the user, so they are rendered as a short line instead of being dropped.
     */
    private data class RdapAnswer(val text: String?, val isError: Boolean)

    private fun flattenRdap(content: String, query: String): RdapAnswer? {
        val map = parseJsonMap(content) ?: return null

        val errorCode = map["errorCode"]
        if (errorCode != null) {
            val code = (errorCode as? Number)?.toInt() ?: 0
            val title = (map["title"] as? String)?.trim().orEmpty()
            val message = if (code == 404 || title.equals("Bad Request", ignoreCase = true)) {
                "no matching object"
            } else {
                title.ifBlank { "lookup error" }
            }
            return RdapAnswer("RDAP: $message ($code)".trim(), isError = true)
        }

        val sb = StringBuilder()
        sb.appendLine("% RDAP result for $query")
        val singleKeys = listOf(
            "ldhName", "handle", "name", "type", "startAddress", "endAddress", "country"
        )
        singleKeys.forEach { key ->
            (map[key] as? String)?.takeIf { it.isNotBlank() }?.let { sb.appendLine("$key: $it") }
        }
        (map["status"] as? List<*>)?.filterIsInstance<String>()?.takeIf { it.isNotEmpty() }?.let {
            sb.appendLine("status: ${it.joinToString(", ")}")
        }
        (map["nameservers"] as? List<*>)?.forEach { ns ->
            val name = (ns as? Map<*, *>)?.get("ldhName") as? String
            if (!name.isNullOrBlank()) sb.appendLine("nameserver: $name")
        }
        (map["events"] as? List<*>)?.forEach { ev ->
            (ev as? Map<*, *>)?.let {
                sb.appendLine("event: ${it["eventAction"]} ${it["eventDate"]}")
            }
        }
        (map["entities"] as? List<*>)?.forEach { ent ->
            (ent as? Map<*, *>)?.let { e ->
                val handle = e["handle"]
                val roles = (e["roles"] as? List<*>)?.joinToString(",")
                sb.appendLine("entity: $handle ($roles)")
                val vcardArray = e["vcardArray"] as? List<*>
                val vcard = vcardArray?.getOrNull(1) as? List<*>
                if (vcard != null) {
                    vcard.forEach { item ->
                        val f = item as? List<*>
                        val field = f?.getOrNull(0) as? String
                        if (f != null && f.size >= 4 && field in VCARD_FIELDS) {
                            sb.appendLine("  $field: ${f[3]}")
                        }
                    }
                }
            }
        }
        (map["remarks"] as? List<*>)?.forEach { r ->
            (r as? Map<*, *>)?.let {
                sb.appendLine("remark: ${it["title"]}: ${it["description"]}")
            }
        }
        val text = if (sb.lines().size <= 2) null else sb.toString().trim()
        return RdapAnswer(text, isError = false)
    }

    /** Short summary line for list views: registry / network name / country. */
    fun summarize(text: String): String {
        val keys = listOf(
            "netname", "OrgName", "org-name", "org", "Network Name",
            "ldhName", "domain name", "Domain Name", "country", "Country", "descr"
        )
        for (key in keys) {
            val line = text.lines().firstOrNull {
                it.startsWith(key, ignoreCase = true) && it.contains(':')
            }
            if (line != null) {
                return line.substringAfter(':').trim().take(60)
            }
        }
        return ""
    }
}
