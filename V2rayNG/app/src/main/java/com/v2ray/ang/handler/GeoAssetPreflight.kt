package com.v2ray.ang.handler

import com.google.gson.JsonElement
import com.google.gson.JsonParser

/** Read-only guard for cores whose geo loader dereferences a failed OpenAsset result. */
internal object GeoAssetPreflight {
    /** Names are for file lookup only: never log this list (custom names may be private). */
    fun requiredAssets(raw: String): Set<String> {
        val root = JsonParser.parseString(raw)
        val result = linkedSetOf<String>()
        fun reference(value: String) {
            when {
                value.startsWith("geoip:") -> result.add("geoip.dat")
                value.startsWith("geosite:") -> result.add("geosite.dat")
                else -> {
                    val prefix = listOf("ext:", "ext-ip:", "ext-domain:").firstOrNull { value.startsWith(it) }
                    if (prefix != null) {
                        val parts = value.substring(prefix.length).split(':')
                        // Match the native loader; invalid references remain native config errors.
                        if (parts.size == 2 && parts[0].isNotEmpty()) result.add(parts[0])
                    }
                }
            }
        }
        fun references(node: JsonElement?) {
            if (node == null || node.isJsonNull) return
            if (node.isJsonArray) node.asJsonArray.forEach { references(it) }
            if (node.isJsonPrimitive && node.asJsonPrimitive.isString) reference(node.asString)
        }
        fun visit(node: JsonElement) {
            if (node.isJsonArray) node.asJsonArray.forEach { visit(it) }
            if (!node.isJsonObject) return
            node.asJsonObject.entrySet().forEach { (key, value) ->
                when (key) {
                    "domain", "domains", "ip", "source", "sourceIP", "localIP", "expectIPs", "expectedIPs" -> references(value)
                    "hosts" -> if (value.isJsonObject) value.asJsonObject.keySet().forEach(::reference)
                }
                visit(value)
            }
        }
        visit(root)
        return result
    }

    /** Callback must mirror the native external-directory then packaged-basename lookup. */
    fun requireAvailable(raw: String, canOpen: (String) -> Boolean) {
        val missing = requiredAssets(raw).filterNot(canOpen)
        if (missing.isEmpty()) return
        val kinds = linkedSetOf<String>()
        if ("geoip.dat" in missing) kinds.add("geoip.dat")
        if ("geosite.dat" in missing) kinds.add("geosite.dat")
        if (missing.any { it != "geoip.dat" && it != "geosite.dat" }) kinds.add("custom geo database")
        // Never include raw JSON, arbitrary filenames, domain rules, endpoints or credentials.
        throw IllegalArgumentException("Required geo assets unavailable: ${kinds.joinToString()}. Install or update routing assets before starting the core.")
    }
}
