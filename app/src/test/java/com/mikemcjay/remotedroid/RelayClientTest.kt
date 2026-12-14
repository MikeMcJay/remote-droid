package com.mikemcjay.remotedroid

import com.mikemcjay.remotedroid.server.RelayClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RelayClientTest {

    @Test
    fun buildsIngestWsUrlCorrectly() {
        assertEquals(
            "wss://stream.example.com/ingest?room=tesla1&secret=my-secret",
            RelayClient.buildIngestWsUrl("https://stream.example.com/", "tesla1", "my-secret")
        )
        assertEquals(
            "ws://192.168.1.10:8080/ingest?room=default&secret=s1",
            RelayClient.buildIngestWsUrl("http://192.168.1.10:8080", "", "s1")
        )
    }

    @Test
    fun buildsBrowserUrlCorrectly() {
        assertEquals(
            "https://stream.example.com/?room=tesla1",
            RelayClient.buildBrowserUrl("wss://stream.example.com/", "tesla1")
        )
        assertEquals(
            "https://stream.example.com/?room=tesla1",
            RelayClient.buildBrowserUrl("stream.example.com", "tesla1")
        )
    }

    @Test
    fun parsesRelayStateActiveWssViewers() {
        assertEquals(0, RelayClient.parseActiveWssViewers("""{"type":"relay-state","activeWssViewers":0}"""))
        assertEquals(2, RelayClient.parseActiveWssViewers("""{"activeWssViewers": 2, "type": "relay-state"}"""))
        assertNull(RelayClient.parseActiveWssViewers("""{"type":"viewer-joined","viewerId":"abc"}"""))
    }
}
