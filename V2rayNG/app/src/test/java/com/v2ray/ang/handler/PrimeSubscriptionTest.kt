package com.v2ray.ang.handler

import org.junit.Assert.*
import org.junit.Test

class PrimeSubscriptionTest {
    @Test fun recognizesOnlyPrimeSubscriptionLinks() {
        assertTrue(PrimeSubscription.matches("https://prime.guteam.net/subscription/code123"))
        assertTrue(PrimeSubscription.matches("prime.guteam.net/subscription/code123?x=1"))
        assertEquals("https://prime.guteam.net/subscription/code123", PrimeSubscription.normalize(" prime.guteam.net/subscription/code123 "))
        assertFalse(PrimeSubscription.matches("https://prime.guteam.net.evil.example/subscription/code"))
        assertFalse(PrimeSubscription.matches("https://prime.guteam.net/subscription/"))
        assertFalse(PrimeSubscription.matches("https://prime.guteam.net/other/code"))
        assertFalse(PrimeSubscription.matches("https://prime.guteam.net@evil.example/subscription/code"))
    }
}
