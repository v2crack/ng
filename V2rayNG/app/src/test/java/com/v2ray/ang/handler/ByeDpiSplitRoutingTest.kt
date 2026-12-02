package com.v2ray.ang.handler

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ByeDpiSplitRoutingTest {
    @Test fun selectedDomainsGetPriorityAndExistingRoutesArePreserved() {
        val raw = """{
            "outbounds":[{"tag":"proxy","protocol":"vless"}],
            "routing":{"rules":[{"outboundTag":"proxy","network":"tcp,udp"}]},
            "inbounds":[{"protocol":"tun","sniffing":{"destOverride":["fakedns"],"routeOnly":true}}]
        }"""
        val result = JsonParser.parseString(
            ByeDpiSplitRouting.apply(raw, ByeDpiSplitRouting.matchers("youtube.com", "(^|[.])example[.]org$"), 12345, "xray", "test")
        ).asJsonObject
        val rules = result.getAsJsonObject("routing").getAsJsonArray("rules")
        assertEquals("udp", rules[0].asJsonObject.get("network").asString)
        assertEquals("v2crackng-split-block", rules[0].asJsonObject.get("outboundTag").asString)
        val expected = listOf("domain:youtube.com", "regexp:(^|[.])example[.]org$")
        assertEquals(expected, rules[0].asJsonObject.getAsJsonArray("domain").map { it.asString })
        assertEquals(expected, rules[1].asJsonObject.getAsJsonArray("domain").map { it.asString })
        assertEquals("v2crackng-split-byedpi", rules[1].asJsonObject.get("outboundTag").asString)
        assertEquals("proxy", rules[2].asJsonObject.get("outboundTag").asString)
        val outbound = result.getAsJsonArray("outbounds")[1].asJsonObject
        assertEquals("socks", outbound.get("protocol").asString)
        val server = outbound.getAsJsonObject("settings").getAsJsonArray("servers")[0].asJsonObject
        assertEquals("127.0.0.1", server.get("address").asString)
        assertEquals("xray", server.getAsJsonArray("users")[0].asJsonObject.get("user").asString)
        val sniffing = result.getAsJsonArray("inbounds")[0].asJsonObject.getAsJsonObject("sniffing")
        assertEquals(listOf("fakedns", "http", "tls", "quic"), sniffing.getAsJsonArray("destOverride").map { it.asString })
    }

    @Test fun acceptsRegexOnlyAndRejectsUnsupportedPatterns() {
        assertEquals(listOf("regexp:^cdn[0-9]{2,4}[.]example[.]com$"),
            ByeDpiSplitRouting.matchers("", "regexp:^cdn[0-9]{2,4}[.]example[.]com$"))
        assertThrows(com.google.re2j.PatternSyntaxException::class.java) { ByeDpiSplitRouting.matchers("", "(?=youtube)") }
        assertThrows(IllegalArgumentException::class.java) { ByeDpiSplitRouting.matchers("", "") }
    }

    @Test fun acceptsDomainSuffixesAndRejectsUrls() {
        assertEquals(listOf("youtube.com", "example.net"), ByeDpiSplitRouting.domains(" YouTube.com., example.net\nyoutube.com"))
        assertThrows(IllegalArgumentException::class.java) { ByeDpiSplitRouting.domains("https://youtube.com/watch") }
        assertThrows(IllegalArgumentException::class.java) { ByeDpiSplitRouting.domains("127.0.0.1") }
    }
}
