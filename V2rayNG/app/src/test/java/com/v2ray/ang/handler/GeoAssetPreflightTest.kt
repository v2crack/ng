package com.v2ray.ang.handler

import org.junit.Assert.*
import org.junit.Test

class GeoAssetPreflightTest {
    @Test fun findsRoutingAndDnsReferencesWithoutChangingJson() {
        val raw = """{"routing":{"rules":[{"domain":["geosite:category@attr"],"ip":["geoip:!private"],"sourceIP":["ext-ip:custom.dat:code"]}]},"dns":{"hosts":{"geosite:category":"127.0.0.1"},"servers":[{"domains":["ext-domain:other.dat:code"],"expectIPs":["geoip:private"]}]}}"""
        assertEquals(setOf("geosite.dat", "geoip.dat", "custom.dat", "other.dat"), GeoAssetPreflight.requiredAssets(raw))
        val opened = mutableListOf<String>()
        GeoAssetPreflight.requireAvailable(raw) { opened.add(it); true }
        assertEquals(4, opened.size)
    }

    @Test fun supportsExternalPrefixAndIgnoresNonGeoDataAndNulls() {
        val raw = """{"routing":{"rules":[{"domains":["ext:custom.dat:group","domain:example.invalid"],"source":["ext-ip:custom.dat:!group"],"ip":null}]},"outbounds":[{"settings":{"password":"geosite:secret"},"streamSettings":{"wsSettings":{"path":"ext:secret:secret"}}}],"stats":null,"policy":null}"""
        assertEquals(setOf("custom.dat"), GeoAssetPreflight.requiredAssets(raw))
        GeoAssetPreflight.requireAvailable("""{"outbounds":[{"protocol":"freedom"},{"protocol":"blackhole"}]}""") { fail("No assets required"); false }
    }

    @Test fun missingFilesFailBeforeNativeWithoutLeakingCustomNames() {
        val raw = """{"routing":{"rules":[{"ip":["geoip:private"],"domain":["geosite:category","ext:private-provider-secret.dat:private-group"]}]}}"""
        try {
            GeoAssetPreflight.requireAvailable(raw) { false }
            fail("Expected missing asset failure")
        } catch (error: IllegalArgumentException) {
            val message = error.message.orEmpty()
            assertTrue(message.contains("geoip.dat"))
            assertTrue(message.contains("geosite.dat"))
            assertTrue(message.contains("custom geo database"))
            assertFalse(message.contains("private-provider"))
            assertFalse(message.contains("private-group"))
            assertFalse(message.contains(raw))
        }
    }

    @Test fun deduplicatesAndOnlyChecksRequiredFiles() {
        val raw = """{"routing":{"rules":[{"ip":["geoip:private","geoip:other"]}]}}"""
        val calls = mutableListOf<String>()
        GeoAssetPreflight.requireAvailable(raw) { calls.add(it); true }
        assertEquals(listOf("geoip.dat"), calls)
    }
}
