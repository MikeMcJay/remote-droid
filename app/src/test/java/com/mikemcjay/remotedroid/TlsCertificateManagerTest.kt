package com.mikemcjay.remotedroid

import com.mikemcjay.remotedroid.aap.AapTlsTransport
import com.mikemcjay.remotedroid.server.TlsCertificateManager
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.Provider
import java.security.Security
import java.security.cert.X509Certificate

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
}
