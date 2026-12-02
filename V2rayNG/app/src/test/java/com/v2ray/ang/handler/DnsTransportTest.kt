package com.v2ray.ang.handler

import org.junit.Assert.assertEquals
import org.junit.Test

class DnsTransportTest {
    @Test fun convertsBareIpv4AndBracketsIpv6() {
        assertEquals("tcp://1.1.1.1", DnsTransport.preferTcp("1.1.1.1", true))
        assertEquals("tcp://[2606:4700:4700::1111]", DnsTransport.preferTcp("2606:4700:4700::1111", true))
        assertEquals("tcp://[::1]", DnsTransport.preferTcp("::1", true))
        assertEquals("tcp://[::ffff:192.0.2.1]", DnsTransport.preferTcp("::ffff:192.0.2.1", true))
    }

    @Test fun preservesExplicitTransportsNamesAndInvalidInputs() {
        for (address in listOf("https://dns.example/dns-query", "tcp://1.1.1.1", "tcp://[::1]", "tls://dns.example", "quic://dns.example", "localhost", "fakedns", "dns.example", "1.1.1.1:5353", "999.1.1.1", "::::", "", "[::1]")) {
            assertEquals(address, DnsTransport.preferTcp(address, true))
        }
    }

    @Test fun disabledModePreservesAllAddresses() {
        for (address in listOf("1.1.1.1", "2606:4700:4700::1111", "https://dns.example/dns-query")) {
            assertEquals(address, DnsTransport.preferTcp(address, false))
        }
    }

    @Test fun normalizationIsIdempotent() {
        for (address in listOf("1.1.1.1", "::1", "https://dns.example/dns-query")) {
            val normalized = DnsTransport.preferTcp(address, true)
            assertEquals(normalized, DnsTransport.preferTcp(normalized, true))
        }
    }
}
