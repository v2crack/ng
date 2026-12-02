package com.v2ray.ang.handler

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class CustomConfigHevAdapterTest {
    private fun json(value: String) = JsonParser.parseString(value).asJsonObject
    private fun adapt(source: JsonObject, user: String? = null, pass: String? = null) =
        CustomConfigHevAdapter.adapt(source, 10808, user, pass)

    @Test
    fun preservesProviderConfigurationAndRoutingIdentityWithoutMutatingSource() {
        val source = json("""{
          "inbounds":[{"tag":"wumpus-in","protocol":"socks","port":2080,"listen":"0.0.0.0",
            "settings":{"auth":"password","accounts":[{"user":"old","pass":"old"}],"udp":false,"userLevel":8,"extension":42},
            "sniffing":{"enabled":true,"routeOnly":true},"providerField":{"x":1}}],
          "outbounds":[{"tag":"custom","protocol":"vless","extension":{"x":1}}],
          "routing":{"rules":[{"inboundTag":["wumpus-in"],"balancerTag":"pool"}],"balancers":[{"tag":"pool"}]},
          "dns":{"servers":["localhost"],"extension":true},
          "observatory":{"subjectSelector":["custom"]},"unknown":{"fraction":1.25}
        }""")
        val original = source.deepCopy()
        val result = adapt(source)
        assertEquals(original, source)
        for (key in listOf("outbounds", "routing", "dns", "observatory", "unknown")) {
            assertEquals(key, source.get(key), result.get(key))
        }
        val before = source.getAsJsonArray("inbounds")[0].asJsonObject
        val inbound = result.getAsJsonArray("inbounds")[0].asJsonObject
        for (key in listOf("tag", "sniffing", "providerField", "protocol")) {
            assertEquals(key, before.get(key), inbound.get(key))
        }
        assertEquals(10808, inbound.get("port").asInt)
        assertEquals("127.0.0.1", inbound.get("listen").asString)
        val settings = inbound.getAsJsonObject("settings")
        assertEquals("noauth", settings.get("auth").asString)
        assertFalse(settings.has("accounts"))
        assertTrue(settings.get("udp").asBoolean)
        assertEquals("127.0.0.1", settings.get("ip").asString)
        assertEquals(8, settings.get("userLevel").asInt)
        assertEquals(42, settings.get("extension").asInt)
    }

    @Test
    fun configuresAuthExactlyAndIsIdempotent() {
        val result = adapt(json("""{"inbounds":[{"protocol":"socks","settings":null}]}"""), "a'b", "p:word")
        val settings = result.getAsJsonArray("inbounds")[0].asJsonObject.getAsJsonObject("settings")
        assertEquals("password", settings.get("auth").asString)
        assertEquals(json("""{"user":"a'b","pass":"p:word"}"""), settings.getAsJsonArray("accounts")[0])
        assertEquals(result, adapt(result, "a'b", "p:word"))
        for ((user, pass) in listOf(null to "pass", "user" to null, null to null)) {
            val noAuth = adapt(result, user, pass).getAsJsonArray("inbounds")[0].asJsonObject.getAsJsonObject("settings")
            assertEquals("noauth", noAuth.get("auth").asString)
            assertFalse(noAuth.has("accounts"))
        }
    }

    @Test
    fun prefersExistingRuntimePortAndPreservesOtherListeners() {
        val source = json("""{"inbounds":[
          {"protocol":"http","port":8888,"tag":"http"},
          {"protocol":"socks","port":2080,"tag":"provider-first"},
          {"protocol":"socks","port":10808,"tag":"provider-runtime"}
        ]}""")
        val result = adapt(source).getAsJsonArray("inbounds")
        assertEquals(source.getAsJsonArray("inbounds")[0], result[0])
        assertEquals(source.getAsJsonArray("inbounds")[1], result[1])
        assertEquals("provider-runtime", result[2].asJsonObject.get("tag").asString)
    }

    @Test
    fun addsListenerForMissingNullOrEmptyInbounds() {
        for (raw in listOf("{}", """{"inbounds":null}""", """{"inbounds":[]}""")) {
            val result = adapt(json(raw))
            val inbound = result.getAsJsonArray("inbounds").single().asJsonObject
            assertEquals("socks", inbound.get("protocol").asString)
            assertEquals(10808, inbound.get("port").asInt)
            assertEquals(result, adapt(result))
        }
    }

    @Test
    fun addsUniqueTagWithoutRenamingExistingInbound() {
        val source = json("""{"inbounds":[{"tag":"socks","protocol":"http","port":8888},
          {"tag":"socks-hev-1","protocol":"dokodemo-door","port":5353}],
          "routing":{"rules":[{"inboundTag":["socks"],"outboundTag":"direct"}]}}""")
        val result = adapt(source)
        assertEquals(source.get("routing"), result.get("routing"))
        assertEquals("socks-hev-2", result.getAsJsonArray("inbounds")[2].asJsonObject.get("tag").asString)
        assertEquals(source.getAsJsonArray("inbounds")[0], result.getAsJsonArray("inbounds")[0])
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsConflictingNonSocksListenerInsteadOfBreakingCoreStartup() {
        adapt(json("""{"inbounds":[{"protocol":"http","port":10808},
          {"protocol":"socks","port":2080}]}"""))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsMalformedInboundsInsteadOfDiscardingProviderData() {
        adapt(json("""{"inbounds":{}}"""))
    }
}
