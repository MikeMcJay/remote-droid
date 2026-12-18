package com.mikemcjay.remotedroid

import com.mikemcjay.remotedroid.server.RemoteStreamClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteStreamClientTest {

    @Test
    fun buildsViewerWebSocketUrlsFromFlexibleInputs() {
        assertNull(RemoteStreamClient.buildViewerWsUrl("   "))
        assertEquals(
            "wss://192.168.43.1:8443/ws",
            RemoteStreamClient.buildViewerWsUrl("192.168.43.1")
        )
        assertEquals(
            "wss://192.168.43.1:8443/ws",
            RemoteStreamClient.buildViewerWsUrl("192.168.43.1:8443")
        )
        assertEquals(
            "wss://192.168.43.1:8443/ws",
            RemoteStreamClient.buildViewerWsUrl("https://192.168.43.1:8443/")
        )
        assertEquals(
            "ws://192.168.43.1:8080/ws",
            RemoteStreamClient.buildViewerWsUrl("http://192.168.43.1:8080")
        )
        assertEquals(
            "wss://stream.example.com/ws?room=stream1",
            RemoteStreamClient.buildViewerWsUrl("https://stream.example.com/?room=stream1")
        )
        assertEquals(
            "wss://192.168.1.50:9443/ws",
            RemoteStreamClient.buildViewerWsUrl("wss://192.168.1.50:9443/ws")
        )
    }

    @Test
    fun distinguishesPrivateOrLocalHostsFromPublicDomains() {
        assertTrue(RemoteStreamClient.isLocalOrPrivateHost("192.168.43.1"))
        assertTrue(RemoteStreamClient.isLocalOrPrivateHost("10.0.0.5"))
        assertTrue(RemoteStreamClient.isLocalOrPrivateHost("172.16.10.2"))
        assertTrue(RemoteStreamClient.isLocalOrPrivateHost("172.31.255.1"))
        assertTrue(RemoteStreamClient.isLocalOrPrivateHost("100.64.0.1"))
        assertTrue(RemoteStreamClient.isLocalOrPrivateHost("9.9.0.1").not())
        assertTrue(RemoteStreamClient.isLocalOrPrivateHost("localhost"))
        assertTrue(RemoteStreamClient.isLocalOrPrivateHost("stream.remotedroid.local"))

        assertFalse(RemoteStreamClient.isLocalOrPrivateHost("172.15.0.1"))
        assertFalse(RemoteStreamClient.isLocalOrPrivateHost("172.32.0.1"))
        assertFalse(RemoteStreamClient.isLocalOrPrivateHost("stream.example.com"))
    }
}
