package com.v2ray.ang.handler

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class XhttpRuntimeSafetyTest {
    private fun normalized(value: String): String {
        val raw = """{"streamSettings":{"xhttpSettings":{"extra":{"scMaxEachPostBytes":$value,"keep":"same"}}}}"""
        return JsonParser.parseString(XhttpRuntimeSafety.normalize(raw)).asJsonObject
            .getAsJsonObject("streamSettings").getAsJsonObject("xhttpSettings").getAsJsonObject("extra")
            .get("scMaxEachPostBytes").toString()
    }

    @Test fun clampsUnsafeLowerBoundPreservingProviderMaximum() {
        assertEquals("\"8193-20000\"", normalized("\"1000-20000\""))
        assertEquals("\"8193-8193\"", normalized("\"1024-4096\""))
        assertEquals("8193", normalized("8192"))
        assertEquals("\"8193\"", normalized("\"1024\""))
    }

    @Test fun preservesSafeRangesAndZeroDefault() {
        for (value in listOf("0", "1000000", "\"8193-20000\"", "\"0-0\"")) assertEquals(value, normalized(value))
    }

    @Test fun coversNestedDownloadAndLegacySettingsWithoutChangingUnrelatedData() {
        val raw = """{"routing":{"rules":[{"scMaxEachPostBytes":1}]},"outbounds":[{"streamSettings":{"splithttpSettings":{"scMaxEachPostBytes":"1000-20000","downloadSettings":{"xhttpSettings":{"extra":{"scMaxEachPostBytes":4096}}}}}}],"dns":{"servers":["localhost"]}}"""
        val original = JsonParser.parseString(raw).asJsonObject
        val result = JsonParser.parseString(XhttpRuntimeSafety.normalize(raw)).asJsonObject
        assertEquals(original["routing"], result["routing"])
        assertEquals(original["dns"], result["dns"])
        val settings = result.getAsJsonArray("outbounds").single().asJsonObject.getAsJsonObject("streamSettings").getAsJsonObject("splithttpSettings")
        assertEquals("8193-20000", settings["scMaxEachPostBytes"].asString)
        assertEquals(8193, settings.getAsJsonObject("downloadSettings").getAsJsonObject("xhttpSettings").getAsJsonObject("extra")["scMaxEachPostBytes"].asInt)
        assertEquals(result, JsonParser.parseString(XhttpRuntimeSafety.normalize(result.toString())))
        assertEquals("1000-20000", original.getAsJsonArray("outbounds").single().asJsonObject.getAsJsonObject("streamSettings").getAsJsonObject("splithttpSettings")["scMaxEachPostBytes"].asString)
    }
}
