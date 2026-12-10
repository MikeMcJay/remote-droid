package com.mikemcjay.remotedroid.aap

import android.annotation.SuppressLint
import com.mikemcjay.remotedroid.server.TlsCertificateManager
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509KeyManager
import javax.net.ssl.X509TrustManager

/**
 * Encapsulated TLS 1.2 transport for Android Auto Protocol (AAP).
 * In AAP, the phone acts as TLS server and the Head Unit acts as TLS client,
 * exchanging TLS records wrapped inside Channel 0 MSG_SSL_HANDSHAKE (0x0003) frames.
 */
class AapTlsTransport(
    private val useCustomCert: Boolean = false,
    private val customPkcs12Path: String = "",
    private val customPkcs12Password: String = ""
) {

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
        val ksInfo = if (useCustomCert) {
            require(customPkcs12Path.isNotBlank()) {
                "Custom AAP certificate enabled, but no .p12/.pfx path is set"
            }
            TlsCertificateManager.loadPkcs12FromPath(customPkcs12Path, customPkcs12Password)
        } else {
            val pass = "aap-hu".toCharArray()
            val ks = TlsCertificateManager.createSelfSignedPkcs12Keystore(
                commonName = "Android Auto Head Unit",
                alias = "headunit",
                password = pass
            )
            com.mikemcjay.remotedroid.server.TlsKeystoreInfo(
                keyStore = ks,
                keyAlias = "headunit",
                keyPassword = pass,
                storePassword = pass
            )
        }

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ksInfo.keyStore, ksInfo.keyPassword)

        val baseKm = kmf.keyManagers.filterIsInstance<X509KeyManager>().firstOrNull()
        val keyManagers: Array<KeyManager> = if (baseKm != null) {
            arrayOf(AlwaysReturnClientCertKeyManager(baseKm, ksInfo.keyAlias))
        } else {
            kmf.keyManagers
        }

        val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        })

        return SSLContext.getInstance("TLSv1.2").apply {
            init(keyManagers, trustAll, SecureRandom())
        }
    }

    /**
     * Conscrypt filters out client certificates whose issuer DN is not in the server's
     * CertificateRequest `certificate_authorities` list. Wrap the KeyManager so our head unit
     * certificate is always presented when Android Auto requests a client cert.
     */
    private class AlwaysReturnClientCertKeyManager(
        private val delegate: X509KeyManager,
        private val fallbackAlias: String
    ) : X509ExtendedKeyManager() {

        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
            delegate.getClientAliases(keyType, null) ?: arrayOf(fallbackAlias)

        override fun chooseClientAlias(
            keyType: Array<out String>?,
            issuers: Array<out Principal>?,
            socket: Socket?
        ): String = delegate.chooseClientAlias(keyType, null, socket) ?: fallbackAlias

        override fun chooseEngineClientAlias(
            keyType: Array<out String>?,
            issuers: Array<out Principal>?,
            engine: SSLEngine?
        ): String = (delegate as? X509ExtendedKeyManager)
            ?.chooseEngineClientAlias(keyType, null, engine)
            ?: delegate.chooseClientAlias(keyType, null, null)
            ?: fallbackAlias

        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
            delegate.getServerAliases(keyType, issuers)

        override fun chooseServerAlias(
            keyType: String?,
            issuers: Array<out Principal>?,
            socket: Socket?
        ): String? = delegate.chooseServerAlias(keyType, issuers, socket)

        override fun chooseEngineServerAlias(
            keyType: String?,
            issuers: Array<out Principal>?,
            engine: SSLEngine?
        ): String? = (delegate as? X509ExtendedKeyManager)
            ?.chooseEngineServerAlias(keyType, issuers, engine)
            ?: delegate.chooseServerAlias(keyType, issuers, null)

        override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
            delegate.getCertificateChain(alias)

        override fun getPrivateKey(alias: String?): PrivateKey? =
            delegate.getPrivateKey(alias)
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
