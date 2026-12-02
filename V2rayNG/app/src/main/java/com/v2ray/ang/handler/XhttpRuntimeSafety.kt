package com.v2ray.ang.handler

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive

/** Compatibility guard for bundled Xray cores that panic for packet-up sizes <= buf.Size. */
internal object XhttpRuntimeSafety {
    private const val MIN_POST_BYTES = 8193L

    /** Runtime copy only: never persist this over the provider's original JSON. */
    fun normalize(raw: String): String {
        val root = JsonParser.parseString(raw)
        visit(root)
        return root.toString()
    }

    private fun visit(node: JsonElement) {
        if (node.isJsonArray) node.asJsonArray.forEach(::visit)
        if (!node.isJsonObject) return
        val obj = node.asJsonObject
        // Limit mutation to actual XHTTP transport settings, including nested downloadSettings.
        for (key in listOf("xhttpSettings", "splithttpSettings")) {
            obj.get(key)?.takeIf { it.isJsonObject }?.asJsonObject?.let { settings ->
                adjust(settings)
                settings.get("extra")?.takeIf { it.isJsonObject }?.asJsonObject?.let(::adjust)
            }
        }
        obj.entrySet().toList().forEach { visit(it.value) }
    }

    private fun adjust(settings: JsonObject) {
        val value = settings.get("scMaxEachPostBytes") ?: return
        if (!value.isJsonPrimitive) return
        val text = value.asString.trim()
        val bounds = text.split('-')
        val low = bounds.firstOrNull()?.toLongOrNull() ?: return
        val high = if (bounds.size == 1) low else if (bounds.size == 2) bounds[1].toLongOrNull() ?: return else return
        // Zero means native default, which is safe. Preserve valid ranges byte-for-byte.
        if (high == 0L || low > 8192L) return
        val safeLow = low.coerceAtLeast(MIN_POST_BYTES)
        val safeHigh = high.coerceAtLeast(safeLow)
        settings.add("scMaxEachPostBytes", if (bounds.size == 1 && value.asJsonPrimitive.isNumber)
            JsonPrimitive(safeLow) else JsonPrimitive(if (bounds.size == 1) safeLow.toString() else "$safeLow-$safeHigh"))
    }
}
