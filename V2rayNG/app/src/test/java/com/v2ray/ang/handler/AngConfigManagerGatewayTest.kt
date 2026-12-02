package com.v2ray.ang.handler

import android.util.Log
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.MockedStatic
import org.mockito.Mockito
import org.mockito.Mockito.mockStatic

class AngConfigManagerGatewayTest {

    private lateinit var mockLog: MockedStatic<Log>

    @Before
    fun setUp() {
        mockLog = mockStatic(Log::class.java, Mockito.RETURNS_DEFAULTS)
    }

    @After
    fun tearDown() {
        mockLog.close()
    }

    private fun config(outbounds: String, extra: String = ""): String =
        """{"log":{"loglevel":"error"},${extra}"outbounds":[$outbounds]}"""

    @Test
    fun copiesDefaultDnsWhenLocationHasNone() {
        val raw = config("""{"protocol":"vless","tag":"proxy","settings":{"vnext":[]}}""")
        val dns = """{"tag":"dns-in","servers":[{"address":"100.64.0.1","port":5353}],"queryStrategy":"UseIPv4"}"""

        val result = JSONObject(AngConfigManager.prepareGatewayConfigForTest(raw, emptyList(), dns))
        val servers = result.getJSONObject("dns").getJSONArray("servers")

        assertEquals("100.64.0.1", servers.getJSONObject(0).getString("address"))
        assertEquals(5353, servers.getJSONObject(0).getInt("port"))
    }

    @Test
    fun keepsProviderDnsUntouched() {
        val dns = """"dns":{"tag":"dns-in","servers":[{"address":"100.64.0.1","port":5353}],"queryStrategy":"UseIPv4"},"""
        val raw = config(
            """{"protocol":"vless","tag":"proxy","settings":{"vnext":[]}},""" +
                """{"tag":"block","protocol":"blackhole"}""",
            dns
        )

        val result = JSONObject(AngConfigManager.prepareGatewayConfigForTest(raw, emptyList()))

        val servers = result.getJSONObject("dns").getJSONArray("servers")
        assertEquals(1, servers.length())
        assertEquals("100.64.0.1", servers.getJSONObject(0).getString("address"))
        assertEquals(5353, servers.getJSONObject(0).getInt("port"))
    }

    @Test
    fun copiesReferencedRelayFromDefaultConfig() {
        val relay = """{"protocol":"vless","tag":"proxy-relay","settings":{"vnext":[]}}"""
        val raw = config(
            """{"protocol":"vless","tag":"proxy","streamSettings":{"sockopt":{"dialerProxy":"proxy-relay"}}}"""
        )

        val result = JSONObject(AngConfigManager.prepareGatewayConfigForTest(raw, listOf(relay)))
        val outbounds = result.getJSONArray("outbounds")
        val tags = (0 until outbounds.length()).map { outbounds.getJSONObject(it).getString("tag") }

        assertTrue(tags.contains("proxy-relay"))
        assertEquals(
            "proxy-relay",
            result.getJSONArray("outbounds").getJSONObject(0)
                .getJSONObject("streamSettings").getJSONObject("sockopt").getString("dialerProxy")
        )
    }

    @Test
    fun removesDanglingDialerReference() {
        val raw = config(
            """{"protocol":"vless","tag":"proxy","streamSettings":{"sockopt":{"dialerProxy":"proxy-gone"}}}"""
        )

        val result = JSONObject(AngConfigManager.prepareGatewayConfigForTest(raw, emptyList()))
        val sockopt = result.getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings").getJSONObject("sockopt")

        assertFalse(sockopt.has("dialerProxy"))
    }

    @Test
    fun dropsRuleThatPointsAtMissingOutbound() {
        val raw = config(
            """{"protocol":"vless","tag":"proxy","settings":{"vnext":[]}}""",
            """"routing":{"domainStrategy":"AsIs","rules":[""" +
                """{"type":"field","port":"53","outboundTag":"dns-out"},""" +
                """{"type":"field","port":"443","outboundTag":"block"},""" +
                """{"type":"field","domain":["example.org"],"outboundTag":"missing"}]},"""
        )

        val result = JSONObject(AngConfigManager.prepareGatewayConfigForTest(raw, emptyList()))
        val outbounds = result.getJSONArray("outbounds")
        val tags = (0 until outbounds.length()).map { outbounds.getJSONObject(it).getString("tag") }
        val rules = result.getJSONObject("routing").getJSONArray("rules")

        // dns-out and block are recreated because rules use them.
        assertTrue(tags.contains("dns-out"))
        assertTrue(tags.contains("block"))
        // The unknown rule is gone, the valid ones stay.
        assertEquals(2, rules.length())
        val referenced = (0 until rules.length()).map { rules.getJSONObject(it).getString("outboundTag") }
        assertFalse(referenced.contains("missing"))
    }
}
