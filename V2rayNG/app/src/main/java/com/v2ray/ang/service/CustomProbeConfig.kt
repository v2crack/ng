package com.v2ray.ang.service

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** Builds an isolated listener without rebuilding provider routing/DNS/balancers. */
internal object CustomProbeConfig {
    /**
     * Only observation-backed balancers need time to collect probe results.
     * Unknown/malformed shapes on the inspected path retain warmup conservatively;
     * this is a scheduling hint, not validation of the full core configuration.
     */
    fun needsBalancerWarmup(raw: String): Boolean {
        return try {
            val root = JsonParser.parseString(raw).asJsonObject
            val routing = root.get("routing")?.takeUnless { it.isJsonNull } ?: return false
            val balancers = routing.asJsonObject.get("balancers")
                ?.takeUnless { it.isJsonNull } ?: return false
            if (balancers.asJsonArray.size() == 0) return false
            if (balancers.asJsonArray.any { !it.isJsonObject }) return true
            listOf("observatory", "burstObservatory").any { key ->
                root.get(key)?.let { !it.isJsonNull } == true
            }
        } catch (_: RuntimeException) {
            // Do not turn unrecognized input into a potentially premature probe.
            true
        }
    }

    fun prepare(raw: String, port: Int): String {
        require(port in 1..65535)
        val root = JsonParser.parseString(raw).asJsonObject
        val original = root.get("inbounds")
        require(original == null || original.isJsonNull || original.isJsonArray)
        val socksTag = original?.takeIf { it.isJsonArray }?.asJsonArray
            ?.firstOrNull { it.isJsonObject && it.asJsonObject.get("protocol")?.asString == "socks" }
            ?.asJsonObject?.get("tag")?.takeIf { it.isJsonPrimitive && it.asString.isNotBlank() }?.asString
            ?: "real-ping"
        val inbound = JsonObject().apply {
            addProperty("tag", socksTag)
            addProperty("listen", "127.0.0.1")
            addProperty("port", port)
            addProperty("protocol", "socks")
            add("settings", JsonObject().apply {
                addProperty("auth", "noauth")
                addProperty("udp", false)
            })
        }
        root.add("inbounds", JsonArray().apply { add(inbound) })
        return com.v2ray.ang.handler.XhttpRuntimeSafety.normalize(root.toString())
    }

}
