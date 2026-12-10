package com.mikemcjay.remotedroid

import com.mikemcjay.remotedroid.aap.AapTlsTransport
import com.mikemcjay.remotedroid.server.TlsCertificateManager
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.Provider
import java.security.Security
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class TlsCertificateManagerTest {

    @Test
    fun generatesSelfSignedCertEvenWhenDummyBcProviderExists() {
        val existingBc = Security.getProvider("BC")
        val dummyAdded = if (existingBc == null) {
            // Simulate Android's stripped built-in "BC" provider that lacks SHA256withRSA
            val dummy = object : Provider("BC", 1.0, "Simulated Android stripped BC") {}
            Security.addProvider(dummy)
            true
        } else {
            false
        }

        try {
            val ks = TlsCertificateManager.createSelfSignedPkcs12Keystore(
                commonName = "stream.remotedroid.local",
                alias = "remotedroid",
                password = "secret".toCharArray(),
                sanDnsNames = listOf("localhost", "stream.remotedroid.local"),
                sanIps = listOf("127.0.0.1", "10.10.10.1")
            )
            assertTrue(ks.isKeyEntry("remotedroid"))
            val cert = ks.getCertificate("remotedroid") as X509Certificate
            assertNotNull(cert.subjectAlternativeNames)

            val aapTransport = AapTlsTransport()
            val step = aapTransport.stepHandshake(null)
            assertNotNull(step.outboundBytes)
        } finally {
            if (dummyAdded) {
                Security.removeProvider("BC")
            }
        }
    }

    @Test
    fun aapTransportPresentsClientCertificateWhenServerRequestsMismatchedIssuers() {
        val cert = runMtlsHandshake(AapTlsTransport())
        assertTrue(cert.subjectX500Principal.name.contains("Android Auto Head Unit"))
    }

    @Test
    fun aapTransportLoadsCustomPkcs12ClientCertificateFromDisk() {
        val tempFile = File.createTempFile("aap_custom_", ".p12")
        try {
            val customPass = "custom-pass"
            val customKs = TlsCertificateManager.createSelfSignedPkcs12Keystore(
                commonName = "Custom Head Unit Cert",
                alias = "customhu",
                password = customPass.toCharArray()
            )
            FileOutputStream(tempFile).use { customKs.store(it, customPass.toCharArray()) }

            val client = AapTlsTransport(
                useCustomCert = true,
                customPkcs12Path = tempFile.absolutePath,
                customPkcs12Password = customPass
            )
            val presented = runMtlsHandshake(client)
            assertTrue(presented.subjectX500Principal.name.contains("Custom Head Unit Cert"))
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun aapTransportLoadsEmptyPasswordPkcs12ClientCertificate() {
        val tempFile = File.createTempFile("aap_empty_", ".p12")
        try {
            val emptyPass = CharArray(0)
            val bc = org.bouncycastle.jce.provider.BouncyCastleProvider()
            val srcKs = TlsCertificateManager.createSelfSignedPkcs12Keystore(
                commonName = "Empty Pass Head Unit",
                alias = "emptyhu",
                password = emptyPass
            )
            val key = srcKs.getKey("emptyhu", emptyPass)
            val chain = srcKs.getCertificateChain("emptyhu")
            val bcKs = java.security.KeyStore.getInstance("PKCS12", bc)
            bcKs.load(null, null)
            bcKs.setKeyEntry("emptyhu", key, emptyPass, chain)
            FileOutputStream(tempFile).use { bcKs.store(it, emptyPass) }

            val client = AapTlsTransport(
                useCustomCert = true,
                customPkcs12Path = tempFile.absolutePath,
                customPkcs12Password = ""
            )
            val presented = runMtlsHandshake(client)
            assertTrue(presented.subjectX500Principal.name.contains("Empty Pass Head Unit"))
        } finally {
            tempFile.delete()
        }
    }

    private fun runMtlsHandshake(client: AapTlsTransport): X509Certificate {
        val serverPass = "server-pass".toCharArray()
        val serverKs = TlsCertificateManager.createSelfSignedPkcs12Keystore(
            commonName = "Unrelated Car CA",
            alias = "server",
            password = serverPass
        )
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(serverKs, serverPass)
        }
        val caCert = serverKs.getCertificate("server") as X509Certificate
        var sawClientCert: X509Certificate? = null
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                sawClientCert = chain?.firstOrNull()
            }
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf(caCert)
        }

        val serverCtx = SSLContext.getInstance("TLSv1.2").apply {
            init(kmf.keyManagers, arrayOf<TrustManager>(trustManager), null)
        }
        val serverEngine = serverCtx.createSSLEngine().apply {
            useClientMode = false
            needClientAuth = true
            enabledProtocols = arrayOf("TLSv1.2")
        }
        serverEngine.beginHandshake()

        var clientStep = client.stepHandshake(null)
        var cToS = clientStep.outboundBytes

        for (round in 0 until 16) {
            if (clientStep.handshakeComplete &&
                (serverEngine.handshakeStatus == SSLEngineResult.HandshakeStatus.FINISHED ||
                    serverEngine.handshakeStatus == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING)
            ) {
                break
            }

            if (cToS != null && cToS.isNotEmpty()) {
                val src = ByteBuffer.wrap(cToS)
                val outBuf = ByteBuffer.allocate(65536)
                while (src.hasRemaining() ||
                    serverEngine.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_WRAP ||
                    serverEngine.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_TASK
                ) {
                    when (serverEngine.handshakeStatus) {
                        SSLEngineResult.HandshakeStatus.NEED_UNWRAP -> {
                            val app = ByteBuffer.allocate(32768)
                            val res = serverEngine.unwrap(src, app)
                            if (res.status == SSLEngineResult.Status.BUFFER_UNDERFLOW) break
                        }
                        SSLEngineResult.HandshakeStatus.NEED_TASK -> {
                            var task = serverEngine.delegatedTask
                            while (task != null) {
                                task.run()
                                task = serverEngine.delegatedTask
                            }
                        }
                        SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                            serverEngine.wrap(ByteBuffer.allocate(0), outBuf)
                        }
                        else -> break
                    }
                }
                outBuf.flip()
                val sToC = if (outBuf.hasRemaining()) {
                    ByteArray(outBuf.remaining()).also { outBuf.get(it) }
                } else {
                    null
                }
                cToS = null
                if (sToC != null) {
                    clientStep = client.stepHandshake(sToC)
                    cToS = clientStep.outboundBytes
                }
            }
        }

        assertTrue(
            "Client TLS handshake should complete (serverStatus=${serverEngine.handshakeStatus}, " +
                "clientComplete=${clientStep.handshakeComplete}, sawClientCert=${sawClientCert != null}, " +
                "pendingCToS=${cToS?.size})",
            clientStep.handshakeComplete
        )
        assertNotNull("Server should receive client certificate", sawClientCert)

        val secret = "hello-aap".encodeToByteArray()
        val encrypted = client.encrypt(secret)
        val decBuf = ByteBuffer.allocate(1024)
        serverEngine.unwrap(ByteBuffer.wrap(encrypted), decBuf)
        decBuf.flip()
        val decrypted = ByteArray(decBuf.remaining()).also { decBuf.get(it) }
        assertArrayEquals(secret, decrypted)
        return sawClientCert!!
    }
}
