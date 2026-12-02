package com.v2ray.ang.handler

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

internal object ByeDpiSplitRouting {
    const val ENABLED = "pref_byedpi_split_enabled"
    const val DOMAINS = "pref_byedpi_split_domains"
    const val REGEX_DOMAINS = "pref_byedpi_split_regex_domains"
    const val DEFAULT_DOMAINS = "youtube.com, youtu.be, googlevideo.com, ytimg.com, youtubei.googleapis.com, youtube-nocookie.com"
    private const val SOCKS = "v2crackng-split-byedpi"
    private const val BLOCK = "v2crackng-split-block"
    private val domainLabel = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")

    fun domains(value: String): List<String> =
        value.split(Regex("[,\\s]+")).filter(String::isNotBlank).map { raw ->
            val host = java.net.IDN.toASCII(raw.trimEnd('.')).lowercase(java.util.Locale.ROOT)
            require(host.length <= 253 && '.' in host && host.substringAfterLast('.').any { it in 'a'..'z' }
                && host.split('.').all(domainLabel::matches))
            host
        }.distinct()

    fun regexDomains(value: String): List<String> = value.lineSequence()
        .map(String::trim)
        .filter(String::isNotEmpty)
        .map { line ->
            val expression = line.removePrefix("regexp:")
            require(expression.isNotBlank())
            com.google.re2j.Pattern.compile(expression)
            expression
        }.distinct().toList()

    fun matchers(domains: String, patterns: String): List<String> =
        (domains(domains).map { "domain:$it" } + regexDomains(patterns).map { "regexp:$it" })
            .also { require(it.isNotEmpty()) }

    fun apply(raw: String, matchers: List<String>, port: Int, user: String, password: String): String {
        require(matchers.isNotEmpty() && port in 1..65535)
        val config = JsonParser.parseString(raw).asJsonObject
        val outbounds = config.getAsJsonArray("outbounds")
        require(outbounds.size() > 0 && outbounds.none {
            it.asJsonObject.get("tag")?.asString in setOf(SOCKS, BLOCK)
        })
        outbounds.add(JsonObject().apply {
            addProperty("tag", SOCKS)
            addProperty("protocol", "socks")
            add("settings", JsonObject().apply {
                add("servers", JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("address", "127.0.0.1")
                        addProperty("port", port)
                        add("users", JsonArray().apply {
                            add(JsonObject().apply {
                                addProperty("user", user)
                                addProperty("pass", password)
                            })
                        })
                    })
                })
            })
        })
        outbounds.add(JsonObject().apply {
            addProperty("tag", BLOCK)
            addProperty("protocol", "blackhole")
        })
        val routing = config.getAsJsonObject("routing") ?: JsonObject().also { config.add("routing", it) }
        val previous = routing.getAsJsonArray("rules")
        routing.add("rules", JsonArray().apply {
            add(rule(matchers, "udp", BLOCK))
            add(rule(matchers, "tcp", SOCKS))
            previous?.let { addAll(it) }
        })
        config.getAsJsonArray("inbounds")?.forEach { inbound ->
            val entry = inbound.asJsonObject
            if (entry.get("protocol")?.asString !in setOf("tun", "socks", "http", "mixed")) return@forEach
            val sniffing = entry.getAsJsonObject("sniffing") ?: JsonObject().also { entry.add("sniffing", it) }
            val previousOverrides = sniffing.getAsJsonArray("destOverride")?.map { it.asString }.orEmpty()
            sniffing.addProperty("enabled", true)
            sniffing.add("destOverride", JsonArray().apply {
                (previousOverrides + listOf("http", "tls", "quic")).distinct().forEach { add(it) }
            })
        }
        return config.toString()
    }

    private fun rule(matchers: List<String>, network: String, outbound: String) = JsonObject().apply {
        addProperty("type", "field")
        addProperty("network", network)
        addProperty("outboundTag", outbound)
        add("domain", JsonArray().apply { matchers.forEach { add(it) } })
    }
}
