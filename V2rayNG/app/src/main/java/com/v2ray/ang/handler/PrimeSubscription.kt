package com.v2ray.ang.handler

import java.net.URI

/** Identifies Prime subscription URLs without accepting lookalike hosts or paths. */
object PrimeSubscription {
    fun normalize(value: String): String {
        val trimmed = value.trim()
        return if (trimmed.startsWith("prime.guteam.net/", ignoreCase = true)) "https://$trimmed" else trimmed
    }

    fun matches(value: String): Boolean = try {
        val uri = URI(normalize(value))
        (uri.scheme.equals("https", true) || uri.scheme.equals("http", true)) &&
            uri.host.equals("prime.guteam.net", true) && uri.userInfo == null &&
            uri.path.startsWith("/subscription/") && uri.path.removePrefix("/subscription/").isNotBlank()
    } catch (_: Exception) {
        false
    }
}
