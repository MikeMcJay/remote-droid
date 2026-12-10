package com.mikemcjay.remotedroid.service

import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Local-only VpnService that establishes a deterministic virtual interface on the phone,
 * answers local DNS queries for the configured domain, and forwards all other DNS queries
 * upstream via a protected socket so normal connectivity stays intact.
 */
class LocalVpnService : VpnService() {

    companion object {
        private const val TAG = "LocalVpnService"
        private const val UPSTREAM_DNS = "8.8.8.8"
        const val ACTION_START = "com.mikemcjay.remotedroid.VPN_START"
        const val ACTION_STOP = "com.mikemcjay.remotedroid.VPN_STOP"
        const val EXTRA_VIRTUAL_IP = "virtual_ip"
        const val EXTRA_DOMAIN = "domain"
        const val EXTRA_TARGET_IP = "target_ip"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        /**
         * Parses an IPv4/UDP DNS packet targeting [targetDomain].
         * Returns a DNS A-record reply for type A, or an empty NOERROR reply for AAAA
         * so browsers do not stall waiting for IPv6 resolution.
         */
        fun handleDnsPacketIfMatching(
            packet: ByteArray,
            length: Int,
            targetDomain: String,
            resolvedIp: ByteArray
        ): ByteArray? {
            if (length < 28) return null
            val version = (packet[0].toInt() ushr 4) and 0x0F
            if (version != 4) return null
            val ihl = (packet[0].toInt() and 0x0F) * 4
            if (ihl < 20 || length < ihl + 8) return null
            val proto = packet[9].toInt() and 0xFF
            if (proto != 17) return null // UDP only

            val dstPort = ((packet[ihl + 2].toInt() and 0xFF) shl 8) or (packet[ihl + 3].toInt() and 0xFF)
            if (dstPort != 53) return null

            val dnsOffset = ihl + 8
            val dnsLen = length - dnsOffset
            if (dnsLen < 12) return null

            val qName = parseDnsQName(packet, dnsOffset + 12, length) ?: return null
            if (!qName.first.equals(targetDomain.trimEnd('.'), ignoreCase = true)) {
                return null
            }

            val qEnd = qName.second
            if (qEnd + 4 > length) return null
            val qType = ((packet[qEnd].toInt() and 0xFF) shl 8) or (packet[qEnd + 1].toInt() and 0xFF)
            val qClass = ((packet[qEnd + 2].toInt() and 0xFF) shl 8) or (packet[qEnd + 3].toInt() and 0xFF)
            if (qClass != 1 || (qType != 1 && qType != 28)) return null // IN class, A or AAAA

            val questionLen = (qEnd + 4) - (dnsOffset + 12)
            val includeAnswer = qType == 1
            val answerLen = if (includeAnswer) 16 else 0
            val respDnsLen = 12 + questionLen + answerLen

            val dnsPayload = ByteArray(respDnsLen)
            dnsPayload[0] = packet[dnsOffset]
            dnsPayload[1] = packet[dnsOffset + 1]
            dnsPayload[2] = 0x81.toByte() // QR=1, RD=1
            dnsPayload[3] = 0x80.toByte() // RA=1, RCODE=0
            dnsPayload[4] = 0x00
            dnsPayload[5] = 0x01 // QDCOUNT=1
            dnsPayload[6] = 0x00
            dnsPayload[7] = if (includeAnswer) 0x01 else 0x00

            System.arraycopy(packet, dnsOffset + 12, dnsPayload, 12, questionLen)

            if (includeAnswer) {
                val ans = 12 + questionLen
                dnsPayload[ans] = 0xC0.toByte()
                dnsPayload[ans + 1] = 0x0C.toByte()
                dnsPayload[ans + 2] = 0x00
                dnsPayload[ans + 3] = 0x01 // TYPE A
                dnsPayload[ans + 4] = 0x00
                dnsPayload[ans + 5] = 0x01 // CLASS IN
                ByteBuffer.wrap(dnsPayload, ans + 6, 4).order(ByteOrder.BIG_ENDIAN).putInt(60)
                dnsPayload[ans + 10] = 0x00
                dnsPayload[ans + 11] = 0x04
                System.arraycopy(resolvedIp, 0, dnsPayload, ans + 12, 4)
            }

            return wrapIpv4UdpReply(packet, ihl, dnsPayload)
        }

        fun wrapIpv4UdpReply(requestPacket: ByteArray, requestIhl: Int, udpPayload: ByteArray): ByteArray {
            val respUdpLen = 8 + udpPayload.size
            val respTotalLen = 20 + respUdpLen
            val resp = ByteArray(respTotalLen)

            // IPv4 header
            resp[0] = 0x45.toByte()
            resp[1] = 0x00
            resp[2] = ((respTotalLen ushr 8) and 0xFF).toByte()
            resp[3] = (respTotalLen and 0xFF).toByte()
            resp[6] = 0x40.toByte()
            resp[8] = 64.toByte()
            resp[9] = 17.toByte()
            System.arraycopy(requestPacket, 16, resp, 12, 4)
            System.arraycopy(requestPacket, 12, resp, 16, 4)
            val ipChecksum = computeChecksum(resp, 0, 20)
            resp[10] = ((ipChecksum ushr 8) and 0xFF).toByte()
            resp[11] = (ipChecksum and 0xFF).toByte()

            // UDP header (swap src/dst ports)
            resp[20] = requestPacket[requestIhl + 2]
            resp[21] = requestPacket[requestIhl + 3]
            resp[22] = requestPacket[requestIhl]
            resp[23] = requestPacket[requestIhl + 1]
            resp[24] = ((respUdpLen ushr 8) and 0xFF).toByte()
            resp[25] = (respUdpLen and 0xFF).toByte()

            System.arraycopy(udpPayload, 0, resp, 28, udpPayload.size)
            return resp
        }

        private fun parseDnsQName(packet: ByteArray, start: Int, limit: Int): Pair<String, Int>? {
            val sb = StringBuilder()
            var idx = start
            while (idx < limit) {
                val len = packet[idx].toInt() and 0xFF
                if (len == 0) {
                    return sb.toString() to (idx + 1)
                }
                if ((len and 0xC0) != 0) return null
                idx++
                if (idx + len > limit) return null
                if (sb.isNotEmpty()) sb.append('.')
                sb.append(String(packet, idx, len, Charsets.US_ASCII))
                idx += len
            }
            return null
        }

        private fun computeChecksum(buf: ByteArray, offset: Int, length: Int): Int {
            var sum = 0L
            var i = offset
            while (i < offset + length) {
                val hi = buf[i].toInt() and 0xFF
                val lo = if (i + 1 < offset + length) buf[i + 1].toInt() and 0xFF else 0
                sum += (hi shl 8) or lo
                while ((sum ushr 16) != 0L) {
                    sum = (sum and 0xFFFF) + (sum ushr 16)
                }
                i += 2
            }
            return (sum.inv() and 0xFFFF).toInt()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var tunFd: ParcelFileDescriptor? = null
    private var readerJob: Job? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopVpn()
                stopSelf()
            }
            ACTION_START, null -> {
                val virtualIp = intent?.getStringExtra(EXTRA_VIRTUAL_IP) ?: "9.9.0.1"
                val domain = intent?.getStringExtra(EXTRA_DOMAIN) ?: "stream.remotedroid.local"
                val targetIp = intent?.getStringExtra(EXTRA_TARGET_IP) ?: virtualIp
                startVpn(virtualIp, domain, targetIp)
            }
        }
        return START_NOT_STICKY
    }

    private fun startVpn(virtualIp: String, domain: String, targetIp: String) {
        stopVpn()
        try {
            val dnsServer = deriveNeighborIp(virtualIp)
            val builder = Builder()
                .setSession("RemoteDroid Local Bridge")
                .setMtu(1500)
                .addAddress(virtualIp, 24)
                .addRoute(dnsServer, 32)
                .addDnsServer(dnsServer)

            try {
                builder.addDisallowedApplication(packageName)
            } catch (e: Exception) {
                Log.w(TAG, "Could not disallow self from VPN: ${e.message}")
            }

            val fd = builder.establish()
            if (fd == null) {
                Log.e(TAG, "VpnService.Builder.establish() returned null (permission missing)")
                _isRunning.value = false
                return
            }

            tunFd = fd
            _isRunning.value = true
            val resolvedBytes = InetAddress.getByName(targetIp).address

            readerJob = scope.launch {
                val input = FileInputStream(fd.fileDescriptor)
                val output = FileOutputStream(fd.fileDescriptor)
                val buf = ByteArray(32767)
                try {
                    while (isActive) {
                        val read = input.read(buf)
                        if (read > 0) {
                            val dnsReply = handleDnsPacketIfMatching(buf, read, domain, resolvedBytes)
                            if (dnsReply != null) {
                                synchronized(output) { output.write(dnsReply) }
                            } else if (isUdpDnsPacket(buf, read)) {
                                val pktCopy = buf.copyOf(read)
                                launch {
                                    forwardUpstreamDns(pktCopy, output)
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (isActive) {
                        Log.d(TAG, "TUN loop closed: ${e.message}")
                    }
                }
            }
            Log.i(TAG, "Local VPN started: virtualIp=$virtualIp, dns=$dnsServer, domain=$domain -> $targetIp")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start LocalVpnService", e)
            stopVpn()
        }
    }

    private fun isUdpDnsPacket(packet: ByteArray, length: Int): Boolean {
        if (length < 28) return false
        val version = (packet[0].toInt() ushr 4) and 0x0F
        if (version != 4) return false
        val ihl = (packet[0].toInt() and 0x0F) * 4
        if (ihl < 20 || length < ihl + 8) return false
        if ((packet[9].toInt() and 0xFF) != 17) return false
        val dstPort = ((packet[ihl + 2].toInt() and 0xFF) shl 8) or (packet[ihl + 3].toInt() and 0xFF)
        return dstPort == 53
    }

    private fun forwardUpstreamDns(packet: ByteArray, tunOutput: FileOutputStream) {
        val ihl = (packet[0].toInt() and 0x0F) * 4
        val dnsOffset = ihl + 8
        val dnsLen = packet.size - dnsOffset
        if (dnsLen <= 0) return

        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket()
            if (!protect(socket)) return
            socket.soTimeout = 3000
            val upstream = InetAddress.getByName(UPSTREAM_DNS)
            socket.send(DatagramPacket(packet, dnsOffset, dnsLen, upstream, 53))

            val respBuf = ByteArray(4096)
            val respPkt = DatagramPacket(respBuf, respBuf.size)
            socket.receive(respPkt)
            val dnsResp = respBuf.copyOf(respPkt.length)
            val ipReply = wrapIpv4UdpReply(packet, ihl, dnsResp)
            synchronized(tunOutput) { tunOutput.write(ipReply) }
        } catch (_: Exception) {
            // Best-effort upstream forwarding
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }
    }

    private fun deriveNeighborIp(virtualIp: String): String {
        val parts = virtualIp.split(".")
        if (parts.size == 4) {
            val last = parts[3].toIntOrNull() ?: 1
            val next = if (last == 2) 3 else 2
            return "${parts[0]}.${parts[1]}.${parts[2]}.$next"
        }
        return "9.9.0.2"
    }

    private fun stopVpn() {
        readerJob?.cancel()
        readerJob = null
        try { tunFd?.close() } catch (_: Exception) {}
        tunFd = null
        _isRunning.value = false
    }

    override fun onRevoke() {
        Log.w(TAG, "LocalVpnService revoked by system or another VPN app")
        RemoteDroidRuntime.updateState {
            it.copy(
                vpnActive = false,
                lastError = "Local VPN was revoked by another VPN app (e.g. NordVPN). Disconnect other VPNs for 9.9.0.1 bridge."
            )
        }
        stopVpn()
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopVpn()
        scope.cancel()
        super.onDestroy()
    }
}
