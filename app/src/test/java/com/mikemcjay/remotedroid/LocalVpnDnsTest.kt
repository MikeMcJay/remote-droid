package com.mikemcjay.remotedroid

import com.mikemcjay.remotedroid.service.LocalVpnService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class LocalVpnDnsTest {

    private fun buildIpv4UdpDnsQuery(domain: String, qType: Int = 1): ByteArray {
        val labels = domain.split(".")
        val qnameBytes = mutableListOf<Byte>()
        for (label in labels) {
            qnameBytes.add(label.length.toByte())
            label.toByteArray(Charsets.US_ASCII).forEach { qnameBytes.add(it) }
        }
        qnameBytes.add(0)

        val dnsLen = 12 + qnameBytes.size + 4
        val udpLen = 8 + dnsLen
        val totalLen = 20 + udpLen
        val pkt = ByteArray(totalLen)

        // IPv4 header
        pkt[0] = 0x45.toByte()
        pkt[2] = ((totalLen ushr 8) and 0xFF).toByte()
        pkt[3] = (totalLen and 0xFF).toByte()
        pkt[8] = 64
        pkt[9] = 17 // UDP
        // Src 10.10.10.1 -> Dst 10.10.10.2
        pkt[12] = 10; pkt[13] = 10; pkt[14] = 10; pkt[15] = 1
        pkt[16] = 10; pkt[17] = 10; pkt[18] = 10; pkt[19] = 2

        // UDP header src port 51234 -> dst port 53
        pkt[20] = 0xC8.toByte(); pkt[21] = 0x22
        pkt[22] = 0x00; pkt[23] = 53
        pkt[24] = ((udpLen ushr 8) and 0xFF).toByte()
        pkt[25] = (udpLen and 0xFF).toByte()

        // DNS header txId = 0x1234, QDCOUNT = 1
        pkt[28] = 0x12; pkt[29] = 0x34
        pkt[30] = 0x01; pkt[31] = 0x00
        pkt[32] = 0x00; pkt[33] = 0x01

        var offset = 40
        for (b in qnameBytes) {
            pkt[offset++] = b
        }
        // QTYPE, QCLASS=1 (IN)
        pkt[offset++] = ((qType ushr 8) and 0xFF).toByte()
        pkt[offset++] = (qType and 0xFF).toByte()
        pkt[offset++] = 0; pkt[offset] = 1
        return pkt
    }

    @Test
    fun respondsWithARecordForConfiguredDomain() {
        val query = buildIpv4UdpDnsQuery("stream.remotedroid.local")
        val resolvedIp = byteArrayOf(192.toByte(), 168.toByte(), 43, 1)

        val reply = LocalVpnService.handleDnsPacketIfMatching(
            packet = query,
            length = query.size,
            targetDomain = "stream.remotedroid.local",
            resolvedIp = resolvedIp
        )

        assertNotNull(reply)
        // Check TXID preserved, QR=1, ANCOUNT=1, and final 4 bytes equal resolvedIp
        assertEquals(0x12.toByte(), reply!![28])
        assertEquals(0x34.toByte(), reply[29])
        assertEquals(0x81.toByte(), reply[30])
        assertEquals(1, reply[35].toInt()) // ANCOUNT low byte
        val n = reply.size
        assertEquals(192.toByte(), reply[n - 4])
        assertEquals(168.toByte(), reply[n - 3])
        assertEquals(43.toByte(), reply[n - 2])
        assertEquals(1.toByte(), reply[n - 1])
    }

    @Test
    fun returnsEmptyNoErrorForAaaaQueryOnConfiguredDomain() {
        val query = buildIpv4UdpDnsQuery("stream.remotedroid.local", qType = 28)
        val reply = LocalVpnService.handleDnsPacketIfMatching(
            packet = query,
            length = query.size,
            targetDomain = "stream.remotedroid.local",
            resolvedIp = byteArrayOf(10, 10, 10, 1)
        )
        assertNotNull(reply)
        assertEquals(0x81.toByte(), reply!![30])
        assertEquals(0, reply[35].toInt()) // ANCOUNT = 0
    }

    @Test
    fun ignoresUnrelatedDomains() {
        val query = buildIpv4UdpDnsQuery("example.com")
        val reply = LocalVpnService.handleDnsPacketIfMatching(
            packet = query,
            length = query.size,
            targetDomain = "stream.remotedroid.local",
            resolvedIp = byteArrayOf(10, 10, 10, 1)
        )
        assertNull(reply)
    }
}
