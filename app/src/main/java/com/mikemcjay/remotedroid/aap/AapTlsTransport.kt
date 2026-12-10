package com.mikemcjay.remotedroid.aap

import android.annotation.SuppressLint
import com.mikemcjay.remotedroid.server.TlsCertificateManager
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Encapsulated TLS 1.2 transport for Android Auto Protocol (AAP).
 * In AAP, the phone acts as TLS server and the Head Unit acts as TLS client,
 * exchanging TLS records wrapped inside Channel 0 MSG_SSL_HANDSHAKE (0x0003) frames.
 */
class AapTlsTransport {

    data class HandshakeStepResult(
        val outboundBytes: ByteArray?,
        val handshakeComplete: Boolean
    )

    private val engine: SSLEngine
    private val encryptLock = Any()
    private val decryptLock = Any()
    private var appBufSize: Int
    private var netBufSize: Int

    init {
        val sslContext = createSslContext()
        engine = sslContext.createSSLEngine().apply {
            useClientMode = true
            enabledProtocols = arrayOf("TLSv1.2")
        }
        appBufSize = engine.session.applicationBufferSize
        netBufSize = engine.session.packetBufferSize
        engine.beginHandshake()
    }

    @SuppressLint("TrustAllX509TrustManager", "CustomX509TrustManager")
    private fun createSslContext(): SSLContext {
        val pass = "aap-hu".toCharArray()
        val ks = TlsCertificateManager.createSelfSignedPkcs12Keystore(
            commonName = "Android Auto Head Unit",
            alias = "headunit",
            password = pass
        )

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, pass)

        val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        })

        return SSLContext.getInstance("TLSv1.2").apply {
            init(kmf.keyManagers, trustAll, SecureRandom())
        }
    }

    fun stepHandshake(inboundNetBytes: ByteArray?): HandshakeStepResult {
        val outStream = ByteArrayOutputStream()
        val netIn = if (inboundNetBytes != null) ByteBuffer.wrap(inboundNetBytes) else ByteBuffer.allocate(0)
        val emptyApp = ByteBuffer.allocate(0)

        var loopCount = 0
        while (loopCount++ < 32) {
            when (engine.handshakeStatus) {
                SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                    val netOut = ByteBuffer.allocate(netBufSize.coerceAtLeast(32768))
                    val res = engine.wrap(emptyApp, netOut)
                    netOut.flip()
                    if (netOut.hasRemaining()) {
                        val bytes = ByteArray(netOut.remaining())
                        netOut.get(bytes)
                        outStream.write(bytes)
                    }
                    if (res.status == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                        netBufSize *= 2
                    }
                }
                SSLEngineResult.HandshakeStatus.NEED_UNWRAP -> {
                    if (!netIn.hasRemaining()) {
                        return HandshakeStepResult(
                            outboundBytes = outStream.toByteArray().takeIf { it.isNotEmpty() },
                            handshakeComplete = false
                        )
                    }
                    val appOut = ByteBuffer.allocate(appBufSize.coerceAtLeast(32768))
                    val res = engine.unwrap(netIn, appOut)
                    if (res.status == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
                        return HandshakeStepResult(
                            outboundBytes = outStream.toByteArray().takeIf { it.isNotEmpty() },
                            handshakeComplete = false
                        )
                    }
                    if (res.status == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                        appBufSize *= 2
                    }
                }
                SSLEngineResult.HandshakeStatus.NEED_TASK -> {
                    var task = engine.delegatedTask
                    while (task != null) {
                        task.run()
                        task = engine.delegatedTask
                    }
                }
                SSLEngineResult.HandshakeStatus.FINISHED,
                SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING -> {
                    appBufSize = engine.session.applicationBufferSize
                    netBufSize = engine.session.packetBufferSize
                    return HandshakeStepResult(
                        outboundBytes = outStream.toByteArray().takeIf { it.isNotEmpty() },
                        handshakeComplete = true
                    )
                }
                else -> break
            }
        }

        return HandshakeStepResult(
            outboundBytes = outStream.toByteArray().takeIf { it.isNotEmpty() },
            handshakeComplete = engine.handshakeStatus == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING ||
                engine.handshakeStatus == SSLEngineResult.HandshakeStatus.FINISHED
        )
    }

    fun encrypt(plainBytes: ByteArray): ByteArray = synchronized(encryptLock) {
        val src = ByteBuffer.wrap(plainBytes)
        val out = ByteArrayOutputStream()
        var dst = ByteBuffer.allocate(maxOf(netBufSize, plainBytes.size + 1024))
        while (src.hasRemaining()) {
            dst.clear()
            val res = engine.wrap(src, dst)
            when (res.status) {
                SSLEngineResult.Status.OK -> {
                    dst.flip()
                    val chunk = ByteArray(dst.remaining())
                    dst.get(chunk)
                    out.write(chunk)
                }
                SSLEngineResult.Status.BUFFER_OVERFLOW -> {
                    netBufSize = dst.capacity() * 2
                    dst = ByteBuffer.allocate(netBufSize)
                }
                else -> error("SSLEngine wrap unexpected status: ${res.status}")
            }
        }
        out.toByteArray()
    }

    fun decrypt(cipherBytes: ByteArray): ByteArray = synchronized(decryptLock) {
        val src = ByteBuffer.wrap(cipherBytes)
        val out = ByteArrayOutputStream()
        var dst = ByteBuffer.allocate(maxOf(appBufSize, cipherBytes.size + 1024))
        while (src.hasRemaining()) {
            dst.clear()
            val res = engine.unwrap(src, dst)
            when (res.status) {
                SSLEngineResult.Status.OK -> {
                    dst.flip()
                    val chunk = ByteArray(dst.remaining())
                    dst.get(chunk)
                    out.write(chunk)
                }
                SSLEngineResult.Status.BUFFER_OVERFLOW -> {
                    appBufSize = dst.capacity() * 2
                    dst = ByteBuffer.allocate(appBufSize)
                }
                SSLEngineResult.Status.BUFFER_UNDERFLOW -> {
                    break
                }
                SSLEngineResult.Status.CLOSED -> {
                    break
                }
            }
        }
        out.toByteArray()
    }
}
