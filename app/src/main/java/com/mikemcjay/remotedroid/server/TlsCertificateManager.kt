package com.mikemcjay.remotedroid.server

import android.content.Context
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Date

data class TlsKeystoreInfo(
    val keyStore: KeyStore,
    val keyAlias: String,
    val keyPassword: CharArray,
    val storePassword: CharArray
)

class TlsCertificateManager(private val context: Context) {

    companion object {
        private const val KEYSTORE_FILE = "remotedroid_tls.p12"
        private const val KEYSTORE_META_FILE = "remotedroid_tls.meta"
        private const val DEFAULT_ALIAS = "remotedroid"
        private const val DEFAULT_PASS = "remotedroid-local"

        // Pass the BouncyCastleProvider instance directly so Android's stripped
        // built-in "BC" provider is never resolved by name.
        private val bcProvider by lazy { BouncyCastleProvider() }

        fun createSelfSignedPkcs12Keystore(
            commonName: String,
            alias: String,
            password: CharArray,
            sanDnsNames: List<String> = emptyList(),
            sanIps: List<String> = emptyList()
        ): KeyStore {
            val keyPairGen = KeyPairGenerator.getInstance("RSA")
            keyPairGen.initialize(2048, SecureRandom())
            val keyPair = keyPairGen.generateKeyPair()

            val now = System.currentTimeMillis()
            val notBefore = Date(now - 24L * 60 * 60 * 1000)
            val notAfter = Date(now + 3650L * 24 * 60 * 60 * 1000)
            val serial = BigInteger(64, SecureRandom())
            val subject = X500Name("CN=${commonName.ifBlank { "remotedroid.local" }}, O=RemoteDroid")

            val builder = JcaX509v3CertificateBuilder(
                subject,
                serial,
                notBefore,
                notAfter,
                subject,
                keyPair.public
            )

            val generalNames = mutableListOf<GeneralName>()
            sanDnsNames.distinct().forEach { dns ->
                if (dns.isNotBlank()) {
                    generalNames.add(GeneralName(GeneralName.dNSName, dns.trim()))
                }
            }
            sanIps.distinct().forEach { ip ->
                if (ip.isNotBlank()) {
                    generalNames.add(GeneralName(GeneralName.iPAddress, ip.trim()))
                }
            }
            if (generalNames.isNotEmpty()) {
                builder.addExtension(
                    Extension.subjectAlternativeName,
                    false,
                    GeneralNames(generalNames.toTypedArray())
                )
            }

            val signer = JcaContentSignerBuilder("SHA256withRSA")
                .setProvider(bcProvider)
                .build(keyPair.private)
            val certHolder = builder.build(signer)
            val cert: X509Certificate = JcaX509CertificateConverter()
                .setProvider(bcProvider)
                .getCertificate(certHolder)

            val ks = KeyStore.getInstance("PKCS12")
            ks.load(null, null)
            ks.setKeyEntry(alias, keyPair.private, password, arrayOf(cert))
            return ks
        }
    }

    fun loadOrCreateKeystore(
        customDomain: String,
        sanIps: List<String>,
        useCustomCert: Boolean,
        customPkcs12Path: String,
        customPassword: String
    ): TlsKeystoreInfo {
        if (useCustomCert && customPkcs12Path.isNotBlank()) {
            val customFile = File(customPkcs12Path)
            if (customFile.exists() && customFile.canRead()) {
                val passChars = customPassword.toCharArray()
                val ks = KeyStore.getInstance("PKCS12")
                FileInputStream(customFile).use { ks.load(it, passChars) }
                val alias = ks.aliases().asSequence().firstOrNull { ks.isKeyEntry(it) }
                    ?: error("No key entry found in custom PKCS12 keystore")
                return TlsKeystoreInfo(
                    keyStore = ks,
                    keyAlias = alias,
                    keyPassword = passChars,
                    storePassword = passChars
                )
            }
        }

        val passChars = DEFAULT_PASS.toCharArray()
        val file = File(context.filesDir, KEYSTORE_FILE)
        val metaFile = File(context.filesDir, KEYSTORE_META_FILE)
        val normalizedDomain = customDomain.ifBlank { "remotedroid.local" }.trim()
        val normalizedIps = (listOf("127.0.0.1") + sanIps.map { it.trim() }.filter { it.isNotEmpty() }).distinct().sorted()
        val metaKey = "$normalizedDomain|${normalizedIps.joinToString(",")}"

        if (file.exists() && metaFile.exists() && runCatching { metaFile.readText() }.getOrNull() == metaKey) {
            runCatching {
                val cachedKs = KeyStore.getInstance("PKCS12")
                FileInputStream(file).use { cachedKs.load(it, passChars) }
                if (cachedKs.isKeyEntry(DEFAULT_ALIAS)) {
                    return TlsKeystoreInfo(
                        keyStore = cachedKs,
                        keyAlias = DEFAULT_ALIAS,
                        keyPassword = passChars,
                        storePassword = passChars
                    )
                }
            }
        }

        val ks = createSelfSignedPkcs12Keystore(
            commonName = normalizedDomain,
            alias = DEFAULT_ALIAS,
            password = passChars,
            sanDnsNames = listOf("localhost", normalizedDomain),
            sanIps = normalizedIps
        )
        FileOutputStream(file).use { ks.store(it, passChars) }
        metaFile.writeText(metaKey)

        return TlsKeystoreInfo(
            keyStore = ks,
            keyAlias = DEFAULT_ALIAS,
            keyPassword = passChars,
            storePassword = passChars
        )
    }
}
