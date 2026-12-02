package com.v2ray.ang.handler

import com.google.gson.JsonArray
import com.google.gson.JsonObject

/** Adapts only the local SOCKS entry point; provider routing and outbound data stay intact. */
internal object CustomConfigHevAdapter {
    fun adapt(
        source: JsonObject,
        socksPort: Int,
        username: String?,
        password: String?
    ): JsonObject {
        require(socksPort in 1..65535) { "Invalid local SOCKS port" }
        val result = source.deepCopy()
        val inboundsElement = result.get("inbounds")
        require(inboundsElement == null || inboundsElement.isJsonNull || inboundsElement.isJsonArray) {
            "Invalid custom inbounds"
        }
        val inbounds = inboundsElement?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray().also {
            result.add("inbounds", it)
        }
        val objects = inbounds.filter { it.isJsonObject }.map { it.asJsonObject }
        fun isSocks(inbound: JsonObject): Boolean = inbound.get("protocol")?.let { protocol ->
            protocol.isJsonPrimitive && protocol.asJsonPrimitive.isString && protocol.asString == "socks"
        } == true
        require(objects.none { inbound ->
            !isSocks(inbound) && inbound.get("port")?.let { port ->
                port.isJsonPrimitive && port.asString == socksPort.toString()
            } == true
        }) { "Local SOCKS port conflicts with another custom inbound" }
        val socksInbounds = objects.filter(::isSocks)
        // Prefer the listener already occupying the runtime port; preserve its routing identity.
        val inbound = socksInbounds.firstOrNull { it.get("port")?.let { port ->
            port.isJsonPrimitive && port.asString == socksPort.toString()
        } == true } ?: socksInbounds.firstOrNull() ?: JsonObject().also { added ->
            val tags = inbounds.filter { it.isJsonObject }.mapNotNull {
                it.asJsonObject.get("tag")?.takeIf { tag -> tag.isJsonPrimitive }?.asString
            }.toSet()
            var tag = "socks"
            var suffix = 1
            while (tag in tags) tag = "socks-hev-${suffix++}"
            added.addProperty("tag", tag)
            added.addProperty("protocol", "socks")
            inbounds.add(added)
        }
        inbound.addProperty("listen", "127.0.0.1")
        inbound.addProperty("port", socksPort)
        val settingsElement = inbound.get("settings")
        require(settingsElement == null || settingsElement.isJsonNull || settingsElement.isJsonObject) {
            "Invalid custom SOCKS settings"
        }
        val settings = settingsElement?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject().also {
            inbound.add("settings", it)
        }
        settings.addProperty("udp", true)
        // SOCKS UDP ASSOCIATE must advertise the same local address HEV can reach.
        settings.addProperty("ip", "127.0.0.1")
        if (username != null && password != null) {
            settings.addProperty("auth", "password")
            settings.add("accounts", JsonArray().also { accounts ->
                accounts.add(JsonObject().also { account ->
                    account.addProperty("user", username)
                    account.addProperty("pass", password)
                })
            })
        } else {
            settings.addProperty("auth", "noauth")
            settings.remove("accounts")
        }
        return result
    }
}
