package dev.autobridge.aareceiver

import java.io.ByteArrayInputStream
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * The certificate and key this receiver shows the phone.
 *
 * Android Auto accepts a head unit only when its certificate was issued under Google's automotive
 * root, and Google issues those to head unit makers. This project has none and ships none: the user
 * imports one they are entitled to use. A self-made certificate completes the parsing here and is
 * then refused by the phone, which the session reports as [EndReason.IDENTITY_REJECTED].
 */
class HeadUnitIdentity private constructor(
    private val key: PrivateKey,
    val certificate: X509Certificate,
    /** What the phone's certificate is checked against; never empty. */
    private val roots: List<X509Certificate>,
) {
    fun isValidAt(date: Date): Boolean = !date.before(certificate.notBefore) && !date.after(certificate.notAfter)

    fun sslContext(): SSLContext {
        val store = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("hu", key, CharArray(0), arrayOf(certificate))
        }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, CharArray(0)) }
        return SSLContext.getInstance("TLSv1.2").apply { init(keys.keyManagers, arrayOf(PeerTrust(roots)), null) }
    }

    /**
     * The phone's certificate must be issued by an imported root. The platform's own web roots do not
     * sign phones, and there is no way to connect without this check.
     */
    @Suppress("CustomX509TrustManager")
    private class PeerTrust(private val roots: List<X509Certificate>) : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = check(chain)
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = check(chain)
        override fun getAcceptedIssuers(): Array<X509Certificate> = roots.toTypedArray()

        private fun check(chain: Array<X509Certificate>) {
            val leaf = chain.firstOrNull() ?: throw CertificateException("the peer sent no certificate")
            leaf.checkValidity()
            if (roots.none { root -> runCatching { leaf.verify(root.publicKey) }.isSuccess }) {
                throw CertificateException("the peer's certificate is not from the imported root")
            }
        }
    }

    companion object {
        private val BLOCK = Regex("-----BEGIN ([A-Z0-9 ]+)-----(.*?)-----END \\1-----", RegexOption.DOT_MATCHES_ALL)

        /**
         * Reads a PEM bundle: one private key (PKCS#8 or PKCS#1 RSA), its certificate, and the
         * issuing root, without which the phone could not be checked. Throws [IllegalArgumentException] saying what is wrong.
         */
        fun fromPem(text: String): HeadUnitIdentity {
            var key: PrivateKey? = null
            val certificates = ArrayList<X509Certificate>()
            for (block in BLOCK.findAll(text)) {
                val der = runCatching { Base64.getMimeDecoder().decode(block.groupValues[2].trim()) }
                    .getOrElse { throw IllegalArgumentException("a PEM block is damaged") }
                when (block.groupValues[1]) {
                    "CERTIFICATE" -> certificates += runCatching {
                        CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate
                    }.getOrElse { throw IllegalArgumentException("a certificate cannot be read") }
                    "PRIVATE KEY" -> key = privateKey(der)
                    "RSA PRIVATE KEY" -> key = privateKey(wrapPkcs1(der))
                    "ENCRYPTED PRIVATE KEY" -> throw IllegalArgumentException("the private key is password protected")
                }
            }
            val found = key ?: throw IllegalArgumentException("no private key in the file")
            require(certificates.isNotEmpty()) { "no certificate in the file" }
            val leaf = certificates.firstOrNull { matches(found, it) }
                ?: throw IllegalArgumentException("the private key belongs to none of the certificates")
            val roots = (certificates - leaf).filter { it.basicConstraints >= 0 }
            require(roots.isNotEmpty()) { "no root certificate in the file" }
            return HeadUnitIdentity(found, leaf, roots)
        }

        private fun privateKey(der: ByteArray): PrivateKey = listOf("RSA", "EC").firstNotNullOfOrNull { algorithm ->
            runCatching { KeyFactory.getInstance(algorithm).generatePrivate(PKCS8EncodedKeySpec(der)) }.getOrNull()
        } ?: throw IllegalArgumentException("the private key cannot be read")

        /** A signature made with the key and checked with the certificate: works for RSA and EC. */
        private fun matches(key: PrivateKey, certificate: X509Certificate): Boolean = runCatching {
            val name = if (key.algorithm == "RSA") "SHA256withRSA" else "SHA256withECDSA"
            val probe = byteArrayOf(1, 2, 3)
            val signed = java.security.Signature.getInstance(name).run { initSign(key); update(probe); sign() }
            java.security.Signature.getInstance(name).run { initVerify(certificate.publicKey); update(probe); verify(signed) }
        }.getOrDefault(false)

        /** PKCS#1 is the inner part of PKCS#8: version, the rsaEncryption identifier, the key. */
        private fun wrapPkcs1(der: ByteArray): ByteArray {
            val head = byteArrayOf(
                2, 1, 0, 0x30, 13, 6, 9, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 13, 1, 1, 1, 5, 0
            )
            return tlv(0x30, head + tlv(4, der))
        }

        private fun tlv(tag: Int, body: ByteArray): ByteArray {
            val length = when {
                body.size < 0x80 -> byteArrayOf(body.size.toByte())
                body.size < 0x100 -> byteArrayOf(0x81.toByte(), body.size.toByte())
                else -> byteArrayOf(0x82.toByte(), (body.size shr 8).toByte(), body.size.toByte())
            }
            return byteArrayOf(tag.toByte()) + length + body
        }
    }
}
