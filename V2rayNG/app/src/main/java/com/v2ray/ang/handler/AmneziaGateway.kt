package com.v2ray.ang.handler

import android.util.Log
import com.v2ray.ang.fmt.AmneziaFmt
import com.v2ray.ang.util.Utils
import libv2ray.Libv2ray
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/**
 * Amnezia Premium/Free gateway client.
 *
 * A Premium `vpn://` key contains only `api_config` and `auth_data`; the real
 * server config is issued by Amnezia's gateway. This object builds the same
 * request the official client sends to `v1/config`, lets libagw encrypt it and
 * fail over through the S3 proxy list, then returns the decoded config.
 */
object AmneziaGateway {

    private const val TAG = "AmneziaGateway"
    private const val CONFIG_PATH = "v1/config"
    // The gateway currently advertises ~60 locations. Fetching every one on
    // every refresh is slow and mostly redundant; show a useful set instead.
    private const val MAX_LOCATIONS = 12
    private const val INSTALLATION_ID_KEY = "amnezia_gateway_installation_id"

    // Public production values from the official AmneziaVPN build.
    private const val GATEWAY_ENDPOINT = "http://gw.amnezia.org:80/"
    private const val PUBLIC_KEY_PEM = """-----BEGIN PUBLIC KEY-----
MIICIjANBgkqhkiG9w0BAQEFAAOCAg8AMIICCgKCAgEAj5mxl/4DL3Sk89ntxs5G
X3JawGQWIoq6rvNkOzNGuNgedNS2+pi6hZl3Izl1Io9om4KiUlMT6mgLO1hTr9q+
s7CYhlvroFA7ErucF+9L+7FCt0Igi0kIK/R2/vxd/2HaUrorn/aSvvutkYwbfxqW
SwtzE+RuBeDWGvEt937OW0oqYONPYv9E4T56Dz/EZ6v2t8ejAnKLbGD/GocMmipK
7etFSiSMAB2RmaztqTq4NleBepfO80XpYlW9pCSXuHcE8wxHczkzxsbyMAMsG/K3
vUQY6qPtohqqzSSBwa/8u2ptNHBeor7l7DdYXeR/Nqcc4z92VUkZ5lOVR4evkS5V
/wQqp5tnOJEj3NjUhEhXFoNEapbZd1bh6iQoUk7jC1TdvKJ/nPKGZAsHRpr0rNKz
fx/N/Oo6lr2yh/+ps6VxTkbPmB6E85WOO3UvjImZUY0XQdBjWle/4iJLdEC77Nr0
jXhdgeypucy6jkB6iBHMeVMlrNMEV7UxoBR/cCNx55zu/8sml5ByiDvCDT7sRomN
NgVt5S/FaVjYuzFUifJ12ToChXFgESKFmuso7WluEaWvMIGREdrMrKQKHfYLOzWF
2B5ZJDqw4o03fU4J/6rw61M1b+rjVpXMjPnzc2A+RgcjTvXv955gfZkwe4lt5wk/
3j8zMVo3+zLrMTAaEeIUM0UCAwEAAQ==
-----END PUBLIC KEY-----"""

    private val S3_PRIMARY = arrayOf(
        "https://s3.eu-north-1.amazonaws.com/amnezia/",
        "https://storage.googleapis.com/lambda-list/",
        "https://amnzstrg01.blob.core.windows.net/lambda-list/",
        "https://objectstorage.eu-zurich-1.oraclecloud.com/n/zrhfyaq6qxvh/b/lambda-list/o/",
    )

    private val S3_FALLBACK = arrayOf(
        "https://storage.mwsapis.ru/lambda-list/",
        "https://46.8.209.252/lambda-list/",
        "https://s3.cloudruserapi.net/lambda-list/",
    )

    data class KeyInfo(
        val rawKey: String,
        val name: String,
        val serviceType: String,
        val serviceProtocol: String,
        val userCountryCode: String,
        val authData: JSONObject,
    )

    data class Country(
        val code: String,
        val name: String,
        val protocols: List<String>,
    )

    data class FetchResult(
        val configText: String,
        val privateKey: String? = null,
        val publicKey: String? = null,
        val serviceProtocol: String,
        val name: String,
        val countryCode: String = "",
        val countryName: String = "",
        val availableCountries: List<Country> = emptyList(),
        /**
         * Auxiliary outbounds of the default config (`proxy-relay`, `proxy-google`, ...).
         * Location configs reference them by tag but usually ship without the definition.
         */
        val auxOutbounds: List<String> = emptyList(),
        /** `dns` object of the default config, used by locations that ship without one. */
        val dnsConfig: String? = null,
    )

    class GatewayException(message: String) : Exception(message)

    /** Reads `api_config`/`auth_data` from a Premium `vpn://` key. */
    fun parseKey(rawKey: String): KeyInfo? {
        val decoded = AmneziaFmt.decodeVpnKey(rawKey) ?: return null
        val json = try {
            JSONObject(decoded.text)
        } catch (e: Exception) {
            Log.w(TAG, "vpn key is not JSON", e)
            return null
        }
        val api = json.optJSONObject("api_config") ?: return null
        // Free keys may carry an empty auth_data object; Premium keys carry at
        // least {"api_key": "..."}.
        val auth = json.optJSONObject("auth_data") ?: JSONObject()

        val fragment = decoded.nameHint
        val name = fragment.ifBlank {
            json.optString("description").trim().ifBlank {
                json.optString("name").trim()
            }
        }
        return KeyInfo(
            rawKey = rawKey,
            name = name.ifBlank { "Amnezia Premium" },
            serviceType = api.optString("service_type").ifBlank { "amnezia-premium" },
            serviceProtocol = api.optString("service_protocol").ifBlank { "awg" },
            userCountryCode = api.optString("user_country_code"),
            authData = auth,
        )
    }

    /**
     * Requests server configs for a Premium key.
     *
     * For AWG the gateway returns `$WIREGUARD_CLIENT_PRIVATE_KEY` placeholders;
     * [privateKey] must stay stable between updates, otherwise every update
     * looks like a new device to Amnezia.
     */
    fun fetchConfig(
        info: KeyInfo,
        privateKey: String?,
        publicKey: String?,
        serverCountryCode: String? = null,
    ): FetchResult {
        var priv = privateKey
        var pub = publicKey
        if (info.serviceProtocol.equals("awg", ignoreCase = true)) {
            if (priv.isNullOrBlank() || pub.isNullOrBlank()) {
                val pair = newWireGuardKeys()
                priv = pair.first
                pub = pair.second
            }
        } else if (pub.isNullOrBlank()) {
            pub = UUID.randomUUID().toString()
        }

        val payload = JSONObject().apply {
            put("os_version", "android")
            put("app_version", "5.1.0.6")
            put("cli_name", "AmneziaVPN")
            put("distribution", "github")
            put("app_language", Locale.getDefault().language.ifBlank { "en" })
            put("installation_uuid", installationUuid())
            put("service_type", info.serviceType)
            put("service_protocol", info.serviceProtocol)
            if (info.userCountryCode.isNotBlank()) {
                put("user_country_code", info.userCountryCode)
            }
            if (!serverCountryCode.isNullOrBlank()) {
                put("server_country_code", serverCountryCode)
            }
            put("public_key", pub.orEmpty())
            put("auth_data", info.authData)
        }

        val gatewayConfig = JSONObject().apply {
            put("gateway_endpoint", GATEWAY_ENDPOINT)
            put("public_key_pem", PUBLIC_KEY_PEM)
            put("s3_primary_endpoints", JSONArray().apply { S3_PRIMARY.forEach { put(it) } })
            put("s3_fallback_endpoints", JSONArray().apply { S3_FALLBACK.forEach { put(it) } })
            put("is_dev_environment", false)
        }
        val options = JSONObject().apply {
            put("service_type", info.serviceType)
            put("user_country_code", info.userCountryCode)
        }

        val body = try {
            Libv2ray.gatewayPost(
                gatewayConfig.toString(),
                CONFIG_PATH,
                payload.toString(),
                options.toString(),
            )
        } catch (e: Exception) {
            Log.w(TAG, "gateway request failed", e)
            throw GatewayException(e.message ?: "gateway request failed")
        }

        val response = try {
            JSONObject(body)
        } catch (e: Exception) {
            Log.w(TAG, "gateway response is not JSON", e)
            throw GatewayException("gateway returned malformed response")
        }

        val status = response.optInt("http_status", 0)
        val message = response.optString("message").trim()
        if (status >= 400) {
            throw GatewayException(message.ifBlank { "gateway error $status" })
        }

        val config = response.optString("config").trim()
        if (config.isBlank()) {
            throw GatewayException(message.ifBlank { "gateway returned no config" })
        }
        val decoded = AmneziaFmt.decodeVpnKey(config)?.text ?: config
        val configText = decoded.replace("\$WIREGUARD_CLIENT_PRIVATE_KEY", priv.orEmpty())

        val configJson = try {
            JSONObject(decoded)
        } catch (_: Exception) {
            null
        }
        val countryCode = configJson?.optString("server_country_code").orEmpty()
        val countryName = configJson?.optString("server_country_name").orEmpty()
        val countries = parseCountries(configJson)
        val auxOutbounds = configJson?.let { findAuxOutbounds(it) }.orEmpty()
        val dnsConfig = configJson?.optJSONObject("dns")?.toString()

        return FetchResult(
            configText = configText,
            privateKey = priv,
            publicKey = pub,
            serviceProtocol = info.serviceProtocol,
            name = info.name,
            countryCode = countryCode,
            countryName = countryName,
            availableCountries = countries,
            auxOutbounds = auxOutbounds,
            dnsConfig = dnsConfig,
        )
    }

    /**
     * Fetches the default config, then every additional location advertised in
     * its `api_config.available_countries`. The same public key/installation
     * UUID is reused for all locations, so the gateway treats it as one device.
     */
    fun fetchAllConfigs(
        info: KeyInfo,
        privateKey: String?,
        publicKey: String?,
    ): List<FetchResult> {
        val first = fetchConfig(info, privateKey, publicKey)
        val results = mutableListOf(first)
        Log.i(TAG, "gateway config received: ${first.countryCode} ${first.countryName}, ${first.availableCountries.size} locations")
        val seen = mutableSetOf(first.countryCode)
        val wantedProtocol = info.serviceProtocol
        val targets = first.availableCountries.filter { country ->
            country.code.isNotBlank() && seen.add(country.code) &&
                (country.protocols.isEmpty() ||
                    country.protocols.any { it.equals(wantedProtocol, ignoreCase = true) })
        }.take(MAX_LOCATIONS)
        if (targets.isEmpty()) return results

        // The gateway advertises ~60 locations. Sequential requests made a
        // refresh take minutes, so fetch a few locations at a time. Every
        // request reuses the same public key/installation UUID.
        val executor = java.util.concurrent.Executors.newFixedThreadPool(3)
        try {
            val completion = java.util.concurrent.ExecutorCompletionService<FetchResult?>(executor)
            targets.forEach { country ->
                completion.submit(java.util.concurrent.Callable {
                    try {
                        fetchConfig(info, first.privateKey, first.publicKey, country.code)
                            .takeIf { it.configText.isNotBlank() }
                            ?.also { Log.i(TAG, "gateway location ok: ${country.code} ${country.name}") }
                    } catch (e: Exception) {
                        Log.w(TAG, "gateway location ${country.code} failed: ${e.message}")
                        null
                    }
                })
            }
            // Bound the whole refresh: the UI should show the locations that
            // answered in time instead of waiting for slow/dead workers.
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(40)
            repeat(targets.size) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return@repeat
                val future = completion.poll(remaining, java.util.concurrent.TimeUnit.NANOSECONDS)
                    ?: return@repeat
                try {
                    future.get()?.let { results += it }
                } catch (e: Exception) {
                    Log.w(TAG, "gateway location future failed: ${e.message}")
                }
            }
        } finally {
            executor.shutdownNow()
        }
        Log.i(TAG, "gateway configs fetched: ${results.size}/${first.availableCountries.size + 1}")
        // Location configs often omit the relay/entry outbound even though the location server
        // is only reachable through it. Reuse every auxiliary outbound of the default config.
        val aux = first.auxOutbounds
        val dns = first.dnsConfig
        return if (aux.isEmpty() && dns == null) results
        else results.map {
            it.copy(
                auxOutbounds = if (it.auxOutbounds.isEmpty()) aux else it.auxOutbounds,
                dnsConfig = it.dnsConfig ?: dns,
            )
        }
    }

    /** Tags that are part of every generated config and must not be copied as auxiliaries. */
    private val BUILTIN_TAGS = setOf("proxy", "direct", "block", "dns-out")

    /**
     * Outbounds that are not the primary proxy but are referenced by the config (`proxy-relay`,
     * `proxy-google`, ...). Returning all of them lets a location config resolve every
     * `sockopt.dialerProxy` reference, not only the one whose tag happens to contain "relay".
     */
    private fun findAuxOutbounds(config: JSONObject): List<String> {
        val outbounds = config.optJSONArray("outbounds") ?: return emptyList()
        val result = mutableListOf<String>()
        for (i in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(i) ?: continue
            val tag = outbound.optString("tag").trim()
            if (tag.isBlank() || tag in BUILTIN_TAGS) continue
            result += outbound.toString()
        }
        return result
    }

    private fun parseCountries(config: JSONObject?): List<Country> {
        val api = config?.optJSONObject("api_config") ?: return emptyList()
        val array = api.optJSONArray("available_countries") ?: return emptyList()
        val countries = mutableListOf<Country>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val code = obj.optString("server_country_code").trim()
            if (code.isEmpty()) continue
            val name = obj.optString("server_country_name").trim().ifBlank {
                obj.optString("server_country_code_l10n").trim().ifBlank { code }
            }
            val protocols = mutableListOf<String>()
            val protocolsArray = obj.optJSONArray("available_protocols")
            if (protocolsArray != null) {
                for (j in 0 until protocolsArray.length()) {
                    protocolsArray.optString(j).takeIf { it.isNotBlank() }?.let { protocols += it }
                }
            }
            countries += Country(code, name, protocols)
        }
        return countries
    }

    private fun newWireGuardKeys(): Pair<String, String> {
        val json = try {
            Libv2ray.generateWireGuardKeyPair()
        } catch (e: Exception) {
            Log.w(TAG, "wireguard key generation failed", e)
            ""
        }
        if (json.isBlank()) throw GatewayException("cannot generate WireGuard keys")
        return try {
            val obj = JSONObject(json)
            obj.getString("privateKey") to obj.getString("publicKey")
        } catch (e: Exception) {
            throw GatewayException("cannot parse generated WireGuard keys")
        }
    }

    private fun installationUuid(): String {
        val existing = MmkvManager.decodeSettingsString(INSTALLATION_ID_KEY, "")
        if (!existing.isNullOrBlank()) return existing
        val id = Utils.getUuid()
        MmkvManager.encodeSettings(INSTALLATION_ID_KEY, id)
        return id
    }
}
