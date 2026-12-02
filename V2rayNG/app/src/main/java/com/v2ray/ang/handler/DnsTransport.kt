package com.v2ray.ang.handler

import java.net.InetAddress

/** Normalize only bare IP literals; never resolve hostnames or rewrite explicit transports. */
internal object DnsTransport {
    fun preferTcp(address: String, enabled: Boolean): String {
        if (!enabled) return address
        val ipv4 = address.split('.').let { parts ->
            parts.size == 4 && parts.all { part ->
                part.isNotEmpty() && part.all { it in '0'..'9' } &&
                    part.toIntOrNull()?.let { it in 0..255 } == true
            }
        }
        if (ipv4) return "tcp://$address"
        // Restrict to numeric characters before InetAddress: this cannot issue a DNS query.
        if (address.contains(':') && address.all { it in "0123456789abcdefABCDEF:." }) {
            val valid = try { InetAddress.getByName(address); true } catch (_: Exception) { false }
            if (valid) return "tcp://[$address]"
        }
        return address
    }
}
