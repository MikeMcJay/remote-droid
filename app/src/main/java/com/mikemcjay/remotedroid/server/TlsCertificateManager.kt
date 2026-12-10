package com.mikemcjay.remotedroid.server

import android.content.Context
import android.net.Uri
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
        private const val MAX_PKCS12_BYTES = 1024L * 1024L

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

        private fun validatePkcs12Header(prefix: ByteArray, sizeBytes: Long) {
            require(sizeBytes > 0L) { "Selected file is empty." }
            require(sizeBytes <= MAX_PKCS12_BYTES) {
                "File is too large (${sizeBytes / 1024} KB) to be a PKCS12 keystore; a .p12/.pfx file is normally under 10 KB."
            }
            if (prefix.size >= 4 &&
                prefix[0] == 0x50.toByte() &&
                prefix[1] == 0x4B.toByte() &&
                prefix[2] == 0x03.toByte() &&
                prefix[3] == 0x04.toByte()
            ) {
                error("Selected file is a ZIP/APK archive (PK header), not a PKCS12 (.p12/.pfx) keystore. Extract the .p12 file first.")
            }
            val ascii = prefix.decodeToString().trimStart()
            if (ascii.startsWith("-----BEGIN")) {
                error("Selected file is PEM text (-----BEGIN ...), not binary PKCS12 (.p12/.pfx). Convert it with openssl pkcs12 -export.")
            }
        }

        /**
         * Loads a PKCS12 (.p12 / .pfx) keystore from [path] using [password].
         * Tries bundled BouncyCastle 1.78 first (handles modern OpenSSL 3 PBES2/AES-256 and
         * HMAC-SHA256), then falls back to the platform PKCS12 provider, and for blank passwords
         * tries both empty char array and null.
         */
        fun loadPkcs12FromPath(path: String, password: String): TlsKeystoreInfo {
            val file = File(path.trim())
            require(file.exists() && file.canRead()) {
                "PKCS12 file not found or unreadable: ${file.absolutePath}"
            }
            val len = file.length()
            val prefix = ByteArray(minOf(len, 32L).toInt())
            FileInputStream(file).use { it.read(prefix) }
            validatePkcs12Header(prefix, len)

            val rawBytes = file.readBytes()
            val passwordCandidates: List<CharArray?> = if (password.isEmpty()) {
                listOf(CharArray(0), null)
            } else {
                val trimmed = password.trim()
                if (trimmed != password) {
                    listOf(password.toCharArray(), trimmed.toCharArray())
                } else {
                    listOf(password.toCharArray())
                }
            }

            val errors = mutableListOf<String>()
            val providers: List<() -> KeyStore> = listOf(
                { KeyStore.getInstance("PKCS12", bcProvider) },
                { KeyStore.getInstance("PKCS12") }
            )

            for (createKs in providers) {
                for (candidate in passwordCandidates) {
                    try {
                        val ks = createKs()
                        rawBytes.inputStream().use { ks.load(it, candidate) }
                        val alias = ks.aliases().asSequence().firstOrNull { ks.isKeyEntry(it) }
                            ?: error("No private key entry found in PKCS12 keystore: ${file.name}")
                        val keyPass = candidate ?: CharArray(0)
                        // Verify private key can actually be unwrapped now rather than later in SSLEngine.
                        val key = ks.getKey(alias, keyPass)
                            ?: error("Private key entry '$alias' could not be unwrapped")
                        if (key !is java.security.PrivateKey) {
                            error("Entry '$alias' is not a private key")
                        }
                        return TlsKeystoreInfo(
                            keyStore = ks,
                            keyAlias = alias,
                            keyPassword = keyPass,
                            storePassword = keyPass
                        )
                    } catch (e: Exception) {
                        val msg = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                        if (!errors.contains(msg)) {
                            errors.add(msg)
                        }
                    }
                }
            }

            error(errors.firstOrNull() ?: "Unable to open PKCS12 keystore: ${file.name}")
        }

        /**
         * Copies a document-picker [uri] into app-private filesDir so it survives app restarts
         * without scoped-storage permission expiry.
         */
        fun importPkcs12ToInternalFile(
            context: Context,
            uri: Uri,
            targetFileName: String
        ): String {
            val temp = File(context.filesDir, "$targetFileName.tmp")
            val dest = File(context.filesDir, targetFileName)
            val input = context.contentResolver.openInputStream(uri)
                ?: error("Unable to open selected certificate file")
            var total = 0L
            input.use { src ->
                FileOutputStream(temp).use { dst ->
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = src.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_PKCS12_BYTES) {
                            break
                        }
                        dst.write(buf, 0, n)
                    }
                }
            }
            if (total > MAX_PKCS12_BYTES) {
                temp.delete()
                error("Selected file is over 1 MB and is not a PKCS12 (.p12/.pfx) keystore.")
            }
            val prefix = ByteArray(minOf(temp.length(), 32L).toInt())
            FileInputStream(temp).use { it.read(prefix) }
            try {
                validatePkcs12Header(prefix, temp.length())
            } catch (e: Exception) {
                temp.delete()
                throw e
            }
            if (dest.exists()) dest.delete()
            check(temp.renameTo(dest)) { "Failed to save imported PKCS12 file" }
            return dest.absolutePath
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
            val customFile = File(customPkcs12Path.trim())
            if (customFile.exists() && customFile.canRead()) {
                return loadPkcs12FromPath(customPkcs12Path, customPassword)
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
