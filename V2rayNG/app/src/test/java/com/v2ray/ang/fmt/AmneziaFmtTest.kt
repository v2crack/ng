package com.v2ray.ang.fmt

import android.util.Log
import com.v2ray.ang.enums.EConfigType
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.MockedStatic
import org.mockito.Mockito
import org.mockito.Mockito.mockStatic
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.Deflater

class AmneziaFmtTest {

    private lateinit var mockLog: MockedStatic<Log>

    @Before
    fun setUp() {
        mockLog = mockStatic(Log::class.java, Mockito.RETURNS_DEFAULTS)
    }

    @After
    fun tearDown() {
        mockLog.close()
    }

    @Test
    fun parsesAwgContainerFromVpnKey() {
        val awgConf = """
            [Interface]
            PrivateKey = aGVsbG8tcHJpdmF0ZS1rZXk=
            Address = 10.8.1.2/32
            DNS = 1.1.1.1
            MTU = 1400
            Jc = 4
            Jmin = 50
            Jmax = 1000
            S1 = 20
            S2 = 30
            H1 = 1234
            H2 = 2345
            H3 = 3456
            H4 = 4567

            [Peer]
            PublicKey = c2VydmVyLXB1YmxpYy1rZXk=
            PresharedKey = cHNr
            Endpoint = 203.0.113.10:55555
            AllowedIPs = 0.0.0.0/0, ::/0
        """.trimIndent()

        val containers = JSONArray().put(
            JSONObject().apply {
                put("container", "amnezia-awg")
                put(
                    "awg",
                    JSONObject().apply {
                        put("port", "55555")
                        put("last_config", JSONObject().put("config", awgConf).toString())
                    }
                )
            }
        )

        val key = vpnKey(
            JSONObject().apply {
                put("name", "Home")
                put("description", "Home server")
                put("containers", containers)
            }
        )

        val result = AmneziaFmt.parse(key)

        assertEquals("Home server", result.title)
        assertEquals(1, result.profiles.size)
        val profile = result.profiles[0].profile
        assertEquals(EConfigType.AMNEZIAWG, profile.configType)
        assertEquals("203.0.113.10", profile.server)
        assertEquals("55555", profile.serverPort)
        assertEquals(4, profile.awgJc)
        assertEquals(1000, profile.awgJmax)
        assertEquals(20, profile.awgS1)
        assertEquals("1234", profile.awgH1)
    }

    @Test
    fun parsesWireGuardAndXrayContainers() {
        val wireGuardConf = """
            [Interface]
            PrivateKey = aGVsbG8tcHJpdmF0ZS1rZXk=
            Address = 10.0.0.2/32

            [Peer]
            PublicKey = c2VydmVyLXB1YmxpYy1rZXk=
            Endpoint = wg.example.org:51820
            AllowedIPs = 0.0.0.0/0
        """.trimIndent()

        val xrayConfig = JSONObject().apply {
            put(
                "inbounds",
                JSONArray().put(
                    JSONObject().apply {
                        put("port", 10808)
                        put("protocol", "socks")
                    }
                )
            )
            put(
                "outbounds",
                JSONArray().put(
                    JSONObject().apply {
                        put("protocol", "vless")
                        put("tag", "proxy")
                        put(
                            "settings",
                            JSONObject().put(
                                "vnext",
                                JSONArray().put(
                                    JSONObject().apply {
                                        put("address", "xray.example.org")
                                        put("port", 443)
                                        put(
                                            "users",
                                            JSONArray().put(JSONObject().put("id", "uuid"))
                                        )
                                    }
                                )
                            )
                        )
                    }
                )
            )
        }

        val containers = JSONArray().apply {
            put(
                JSONObject().apply {
                    put("container", "amnezia-wireguard")
                    put(
                        "wireguard",
                        JSONObject().apply {
                            put("last_config", JSONObject().put("config", wireGuardConf).toString())
                        }
                    )
                }
            )
            put(
                JSONObject().apply {
                    put("container", "amnezia-xray")
                    put(
                        "xray",
                        JSONObject().apply {
                            put("last_config", xrayConfig.toString())
                        }
                    )
                }
            )
        }

        val result = AmneziaFmt.parse(
            vpnKey(
                JSONObject().apply {
                    put("name", "Multi")
                    put("containers", containers)
                }
            )
        )

        assertEquals(2, result.profiles.size)
        val types = result.profiles.map { it.profile.configType }
        assertTrue(types.contains(EConfigType.WIREGUARD))
        assertTrue(types.contains(EConfigType.CUSTOM))

        val custom = result.profiles.first { it.profile.configType == EConfigType.CUSTOM }
        assertNotNull(custom.rawConfig)
        assertEquals("xray.example.org", custom.profile.server)

        // Both entries got distinct names so they stay selectable.
        assertEquals(2, result.profiles.map { it.profile.remarks }.toSet().size)
    }

    @Test
    fun parsesKeyWithFragmentAndStandardBase64() {
        val key = vpnKey(
            JSONObject().apply {
                put("name", "No fragment")
                put("config", wireGuardConf("198.51.100.7"))
            },
            urlSafe = false,
            fragment = "Office"
        )

        val result = AmneziaFmt.parse(key)

        assertEquals("Office", result.title)
        assertEquals(1, result.profiles.size)
        assertEquals("Office", result.profiles[0].profile.remarks)
        assertEquals("198.51.100.7", result.profiles[0].profile.server)
    }

    @Test
    fun parsesBareConfigInsideVpnKey() {
        val result = AmneziaFmt.parse(vpnKey(wireGuardConf("192.0.2.1")))

        assertEquals(1, result.profiles.size)
        assertEquals(EConfigType.WIREGUARD, result.profiles[0].profile.configType)
        assertEquals("192.0.2.1", result.profiles[0].profile.server)
    }

    @Test
    fun buildsConfigFromFieldBasedAwgClientConfig() {
        val lastConfig = JSONObject().apply {
            put("hostName", "198.51.100.20")
            put("clientPrivKey", "aGVsbG8tcHJpdmF0ZS1rZXk=")
            put("serverPubKey", "c2VydmVyLXB1YmxpYy1rZXk=")
            put("clientIp", "10.9.0.2")
            put("mtu", "1280")
        }

        // Server-side fields (port, obfuscation) live next to last_config, as
        // in AwgProtocolConfig::toJson.
        val containers = JSONArray().put(
            JSONObject().apply {
                put("container", "amnezia-awg")
                put(
                    "awg",
                    JSONObject().apply {
                        put("port", "44444")
                        put("junkPacketCount", "5")
                        put("junkPacketMinSize", "60")
                        put("junkPacketMaxSize", "900")
                        put("initPacketJunkSize", "25")
                        put("responsePacketJunkSize", "35")
                        put("initPacketMagicHeader", "111")
                        put("responsePacketMagicHeader", "222")
                        put("last_config", lastConfig.toString())
                    }
                )
            }
        )

        val result = AmneziaFmt.parse(
            vpnKey(JSONObject().put("name", "Fields").put("containers", containers))
        )

        assertEquals(1, result.profiles.size)
        val profile = result.profiles[0].profile
        assertEquals(EConfigType.AMNEZIAWG, profile.configType)
        assertEquals("198.51.100.20", profile.server)
        assertEquals("44444", profile.serverPort)
        assertEquals(5, profile.awgJc)
        assertEquals(25, profile.awgS1)
        assertEquals("111", profile.awgH1)
    }

    @Test
    fun detectsPremiumKeyWithoutConfigs() {
        val key = vpnKey(
            JSONObject().apply {
                put("name", "Amnezia Premium")
                put("description", "Premium service")
                put("configVersion", 2)
                put(
                    "api_config",
                    JSONObject().apply {
                        put("service_type", "amnezia-premium")
                        put("service_protocol", "awg")
                        put("user_country_code", "RU")
                    }
                )
                put("auth_data", JSONObject().put("api_key", "secret"))
            }
        )

        val result = AmneziaFmt.parse(key)

        assertTrue(result.premiumKey)
        assertTrue(result.profiles.isEmpty())
        assertTrue(AmneziaFmt.isPremiumKey(key))
    }

    @Test
    fun parsesListOfKeysAndIgnoresRegularLinks() {
        val first = vpnKey(wireGuardConf("192.0.2.10"), fragment = "One")
        val second = vpnKey(wireGuardConf("192.0.2.11"), fragment = "Two")

        val list = AmneziaFmt.parse("$first\n\n$second")
        assertEquals(2, list.profiles.size)
        assertEquals(setOf("One", "Two"), list.profiles.map { it.profile.remarks }.toSet())

        val regular = AmneziaFmt.parse("vless://uuid@example.org:443?security=tls#Node")
        assertTrue(regular.profiles.isEmpty())
        assertFalse(regular.premiumKey)
    }

    @Test
    fun parsesAmneziaWg31Configuration() {
        val conf = """
            [Interface]
            PrivateKey = aGVsbG8tcHJpdmF0ZS1rZXk=
            Address = 100.85.22.76/32
            Jc = 5
            Jmin = 10
            Jmax = 80
            S1 = 331
            S2 = 664
            S3 = 925
            S4 = 12
            H1 = 1
            H2 = 2
            H3 = 3
            H4 = 4
            HeaderProtectionKey = 4JalqX21WaW+XYbSBASnTdSecYCY3n2+U+tAecddT3c=
            RekeyAfterTime = 100-120
            RekeyTimeout = 3-8
            RejectAfterTime = 150-180
            KeepaliveTimeout = 7-13
            MaxHandshakeAttempts = 15-20
            ContentPaddingAddition = 10-100
            I1 = <b 0x00><rd 9>

            [Peer]
            PublicKey = c2VydmVyLXB1YmxpYy1rZXk=
            PresharedKey = cHNr
            Endpoint = 203.0.113.10:4880
            AllowedIPs = 0.0.0.0/0, ::/0
            PersistentKeepalive = 25-35
        """.trimIndent()

        val profile = AmneziaWgFmt.parseAwgConfFile(conf)

        assertEquals(925, profile.awgS3)
        assertEquals(12, profile.awgS4)
        assertEquals("<b 0x00><rd 9>", profile.awgI1)
        assertEquals("4JalqX21WaW+XYbSBASnTdSecYCY3n2+U+tAecddT3c=", profile.awgHeaderProtectionKey)
        assertEquals("100-120", profile.awgRekeyAfterTime)
        assertEquals("10-100", profile.awgContentPaddingAddition)
        assertEquals("25-35", profile.awgPersistentKeepalive)

        val json = AmneziaWgFmt.toAwgJson(profile).orEmpty()
        assertTrue(json.contains("\"s3\":925"))
        assertTrue(json.contains("\"i1\":"))
        assertTrue(json.contains("\"headerProtectionKey\""))
        assertTrue(json.contains("\"persistentKeepalive\":\"25-35\""))
    }

    @Test
    fun preservesAwgHeaderRangesAndDns() {
        val conf = """
            [Interface]
            PrivateKey = aGVsbG8tcHJpdmF0ZS1rZXk=
            Address = 10.0.0.2/32
            DNS = 10.0.0.1, 10.0.0.2
            H1 = 2147483648
            H2 = 100-200

            [Peer]
            PublicKey = c2VydmVyLXB1YmxpYy1rZXk=
            Endpoint = 203.0.113.10:51820
            AllowedIPs = 0.0.0.0/0
        """.trimIndent()

        val profile = AmneziaWgFmt.parseAwgConfFile(conf)

        assertEquals("2147483648", profile.awgH1)
        assertEquals("100-200", profile.awgH2)
        assertEquals("10.0.0.1, 10.0.0.2", profile.awgDns)

        val json = AmneziaWgFmt.toAwgJson(profile).orEmpty()
        assertTrue(json.contains("\"h1\":\"2147483648\""))
        assertTrue(json.contains("\"h2\":\"100-200\""))
    }

    @Test
    fun doesNotHijackPlainXrayJsonSubscription() {
        val xray = """{"inbounds":[{"port":10808,"protocol":"socks"}],
            "outbounds":[{"protocol":"vless","settings":{"vnext":[{"address":"example.org","port":443,"users":[{"id":"uuid"}]}]}}]}"""

        val result = AmneziaFmt.parse(xray)

        assertTrue(result.profiles.isEmpty())
        assertFalse(result.premiumKey)
    }

    @Test
    fun parsesSubscriptionBodyWithCommentHeader() {
        val key = vpnKey(wireGuardConf("192.0.2.30"), fragment = "Header")
        val body = "#profile-title: Amnezia HTTP sub\n$key\n"

        val result = AmneziaFmt.parse(body)

        assertEquals(1, result.profiles.size)
        assertEquals("Header", result.title)
        assertEquals("192.0.2.30", result.profiles[0].profile.server)
    }

    private fun wireGuardConf(host: String): String = """
        [Interface]
        PrivateKey = aGVsbG8tcHJpdmF0ZS1rZXk=
        Address = 10.0.0.2/32

        [Peer]
        PublicKey = c2VydmVyLXB1YmxpYy1rZXk=
        Endpoint = $host:51820
        AllowedIPs = 0.0.0.0/0
    """.trimIndent()

    private fun vpnKey(json: Any, urlSafe: Boolean = true, fragment: String? = null): String {
        val bytes = if (json is String) json.toByteArray() else json.toString().toByteArray()
        val compressed = qCompress(bytes)
        val encoder = if (urlSafe) Base64.getUrlEncoder() else Base64.getEncoder()
        val payload = encoder.withoutPadding().encodeToString(compressed)
        return "vpn://$payload" + (fragment?.let { "#$it" } ?: "")
    }

    /** Mirrors Qt's qCompress: 4-byte big-endian size followed by a zlib stream. */
    private fun qCompress(data: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION)
        deflater.setInput(data)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (!deflater.finished()) {
            val n = deflater.deflate(buffer)
            out.write(buffer, 0, n)
        }
        deflater.end()

        val size = data.size
        val header = byteArrayOf(
            (size ushr 24).toByte(),
            (size ushr 16).toByte(),
            (size ushr 8).toByte(),
            size.toByte(),
        )
        return header + out.toByteArray()
    }
}
