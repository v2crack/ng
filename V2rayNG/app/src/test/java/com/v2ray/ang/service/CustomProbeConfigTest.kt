package com.v2ray.ang.service

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class CustomProbeConfigTest {
    @Test fun skipsWarmupWithoutBalancers() {
        for (raw in listOf(
            """{}""",
            """{"observatory":{"subjectSelector":["proxy"]}}""",
            """{"routing":null,"burstObservatory":{}}""",
            """{"routing":{}}""",
            """{"routing":{"balancers":null},"observatory":{}}""",
            """{"routing":{"balancers":[]},"burstObservatory":{}}""",
            // Neither root-level nor rule-local balancers are the core schema.
            """{"balancers":[{}],"routing":{"rules":[{"balancers":[{}]}]},"observatory":{}}"""
        )) assertFalse(raw, CustomProbeConfig.needsBalancerWarmup(raw))
    }

    @Test fun warmsUpBalancerWithObservatory() {
        val raw = """{"routing":{"balancers":[{"tag":"auto","selector":["proxy"],"strategy":{"type":"leastPing"}}]},"observatory":{"subjectSelector":["proxy"],"probeURL":"https://example.org/generate_204","probeInterval":"10s","enableConcurrency":true}}"""
        assertTrue(CustomProbeConfig.needsBalancerWarmup(raw))
    }

    @Test fun warmsUpBalancerWithBurstObservatory() {
        val raw = """{"routing":{"balancers":[{"tag":"auto","selector":["proxy"],"strategy":{"type":"leastLoad","settings":{"expected":1}}}]},"burstObservatory":{"subjectSelector":["proxy"],"pingConfig":{"destination":"https://example.org/generate_204","interval":"5m","sampling":2,"timeout":"30s"}}}"""
        assertTrue(CustomProbeConfig.needsBalancerWarmup(raw))
    }

    @Test fun skipsWarmupForBalancersWithoutObservation() {
        for (observation in listOf("", ",\"observatory\":null,\"burstObservatory\":null")) {
            val raw = """{"routing":{"balancers":[{"tag":"auto","selector":["proxy"],"strategy":{"type":"random"}}]}$observation}"""
            assertFalse(raw, CustomProbeConfig.needsBalancerWarmup(raw))
        }
    }

    @Test fun malformedInputConservativelyKeepsWarmup() {
        for (raw in listOf(
            "", "{", "null", "[]", "42",
            """{"routing":[]}""",
            """{"routing":{"balancers":{}}}""",
            """{"routing":{"balancers":"auto"}}""",
            """{"routing":{"balancers":[null]}}""",
            """{"routing":{"balancers":[42]}}""",
            """{"routing":{"balancers":[{}]},"observatory":false}""",
            """{"routing":{"balancers":[{}]},"burstObservatory":[]}"""
        )) assertTrue(raw, CustomProbeConfig.needsBalancerWarmup(raw))
    }

    @Test fun preservesFullProviderComponentsAndSocksRoutingTag() {
        val raw = """{"inbounds":[{"protocol":"http","port":80},{"protocol":"socks","tag":"provider-in","port":10808,"settings":{"auth":"password"}}],"outbounds":[{"tag":"proxy","protocol":"vless","settings":{"vnext":[]}}],"dns":{"servers":["localhost"]},"routing":{"balancers":[{"tag":"auto","selector":["proxy"]}],"rules":[{"inboundTag":["provider-in"],"balancerTag":"auto"}]},"observatory":{"subjectSelector":["proxy"],"probeInterval":"10s"}}"""
        val original = JsonParser.parseString(raw).asJsonObject
        val result = JsonParser.parseString(CustomProbeConfig.prepare(raw, 34567)).asJsonObject
        for (key in listOf("outbounds", "dns", "routing", "observatory")) assertEquals(original[key], result[key])
        val inbound = result.getAsJsonArray("inbounds").single().asJsonObject
        assertEquals("provider-in", inbound["tag"].asString)
        assertEquals("127.0.0.1", inbound["listen"].asString)
        assertEquals(34567, inbound["port"].asInt)
        assertEquals("noauth", inbound.getAsJsonObject("settings")["auth"].asString)
        assertEquals(2, original.getAsJsonArray("inbounds").size())
    }

    @Test fun createsListenerWhenNoInboundExists() {
        for (raw in listOf("{}", "{\"inbounds\":null}", "{\"inbounds\":[]}")) {
            val result = JsonParser.parseString(CustomProbeConfig.prepare(raw, 12345)).asJsonObject
            assertEquals("socks", result.getAsJsonArray("inbounds").single().asJsonObject["protocol"].asString)
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsInvalidPort() { CustomProbeConfig.prepare("{}", 0) }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsMalformedInbounds() { CustomProbeConfig.prepare("{\"inbounds\":{}}", 12345) }
}
