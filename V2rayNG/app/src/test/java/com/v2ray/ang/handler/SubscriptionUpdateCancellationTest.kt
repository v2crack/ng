package com.v2ray.ang.handler

import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class SubscriptionUpdateCancellationTest {
    private class Connection : HttpURLConnection(URL("http://localhost")) {
        val disconnected = CountDownLatch(1)
        override fun disconnect() { disconnected.countDown() }
        override fun usingProxy() = false
        override fun connect() = Unit
    }

    @Test fun cancellationDisconnectsActiveRequestAndRejectsNewOnes() {
        val cancellation = SubscriptionUpdateCancellation()
        val connection = Connection()
        cancellation.attach(connection)
        cancellation.cancel()
        assertTrue(connection.disconnected.await(2, TimeUnit.SECONDS))
        assertThrows(CancellationException::class.java) { cancellation.check() }
        assertThrows(CancellationException::class.java) { cancellation.attach(Connection()) }
    }

    @Test fun completedRequestIsNotDisconnectedByLaterCancellation() {
        val cancellation = SubscriptionUpdateCancellation()
        val connection = Connection()
        cancellation.attach(connection)
        cancellation.detach(connection)
        cancellation.cancel()
        assertEquals(1L, connection.disconnected.count)
    }
}
