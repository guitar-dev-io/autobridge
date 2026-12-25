package dev.autobridge.aareceiver.testpeer

import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder

/**
 * A throwaway certificate authority. Nothing it signs is accepted by a real phone. [oneKey] uses the
 * same key throughout, for an emulator that takes a minute over each.
 */
class TestCertificates(private val oneKey: Boolean = false) {
    private val rootKey = newKey()
    val root: X509Certificate = sign("CN=TEST ROOT - NOT GOOGLE", rootKey, "CN=TEST ROOT - NOT GOOGLE", rootKey, authority = true)
    private val headUnitKey = if (oneKey) rootKey else newKey()
    private val headUnit = sign("CN=TEST HEAD UNIT", headUnitKey, ROOT_NAME, rootKey)
    private val phoneKey = if (oneKey) rootKey else newKey()
    private val phone = sign("CN=TEST PHONE", phoneKey, ROOT_NAME, rootKey)

    fun headUnitPem(trusting: X509Certificate? = root): String =
        pem("PRIVATE KEY", headUnitKey.private.encoded) + pem("CERTIFICATE", headUnit.encoded) +
            trusting?.let { pem("CERTIFICATE", it.encoded) }.orEmpty()

    /** The phone's end: it insists on a head unit certificate from this root, as a real one does from Google's. */
    fun phoneContext(): SSLContext {
        val keys = KeyStore.getInstance("PKCS12").apply { load(null, null); setKeyEntry("phone", phoneKey.private, CharArray(0), arrayOf(phone)) }
        val trust = KeyStore.getInstance("PKCS12").apply { load(null, null); setCertificateEntry("root", root) }
        return SSLContext.getInstance("TLSv1.2").apply {
            init(
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, CharArray(0)) }.keyManagers,
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }.trustManagers,
                null
            )
        }
    }

    private fun newKey(): KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    private fun sign(name: String, key: KeyPair, issuer: String, issuerKey: KeyPair, authority: Boolean = false): X509Certificate {
        val now = System.currentTimeMillis()
        val builder = JcaX509v3CertificateBuilder(
            X500Name(issuer), BigInteger.valueOf(System.nanoTime()), Date(now - DAY), Date(now + 30 * DAY), X500Name(name), key.public
        )
        if (authority) builder.addExtension(Extension.basicConstraints, true, BasicConstraints(true))
        return JcaX509CertificateConverter().getCertificate(builder.build(JcaContentSignerBuilder("SHA256withRSA").build(issuerKey.private)))
    }

    companion object {
        private const val ROOT_NAME = "CN=TEST ROOT - NOT GOOGLE"
        private const val DAY = 86_400_000L
        fun pem(label: String, der: ByteArray): String =
            "-----BEGIN $label-----\n${Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der)}\n-----END $label-----\n"
    }
}
