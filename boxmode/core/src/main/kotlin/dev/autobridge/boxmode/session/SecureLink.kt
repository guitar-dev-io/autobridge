package dev.autobridge.boxmode.session

import dev.autobridge.boxmode.wire.RecordCipher
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

/**
 * The certificate this phone presents: a self-signed one made on the phone.
 *
 * Production head units may accept only the certificate Google issued to its own app. Box Mode does
 * not carry, download, import or imitate that one. A head unit that refuses this identity is not
 * supported, and [EndReason.AuthRefused] says so.
 */
class PhoneIdentity(val privateKey: PrivateKey, val certificate: X509Certificate)

/** The head units the user has approved, by certificate fingerprint. */
fun interface HeadUnitTrust {
    fun isTrusted(fingerprint: String): Boolean
}

/** The car's certificate was not approved by the user; [fingerprint] is null when it sent none. */
class UntrustedHeadUnitException(val fingerprint: String?) : Exception("head unit not trusted: $fingerprint")

fun X509Certificate.fingerprint(): String =
    MessageDigest.getInstance("SHA-256").digest(encoded).joinToString("") { "%02x".format(it) }

/**
 * TLS over messages instead of a socket: handshake bytes travel inside control messages and every
 * later frame payload is a TLS record. The phone is the TLS server.
 *
 * After the handshake one thread may [seal] while another [open]s; SSLEngine allows that.
 */
class SecureLink(identity: PhoneIdentity, private val trust: HeadUnitTrust) : RecordCipher {
    private var untrusted: UntrustedHeadUnitException? = null
    private val engine: SSLEngine = SSLContext.getInstance("TLS").run {
        init(arrayOf(SingleKeyManager(identity)), arrayOf(PinnedTrustManager()), null)
        createSSLEngine()
    }.apply {
        useClientMode = false
        enabledProtocols = arrayOf("TLSv1.2")
        // "Want" rather than "need", so a unit without a certificate is told apart below.
        wantClientAuth = true
    }

    var established = false
        private set

    private var pending = ByteArray(0)

    /** Feeds the head unit's handshake bytes and returns ours to send back, possibly none. */
    fun handshake(incoming: ByteArray): ByteArray {
        try {
            return pump(incoming)
        } catch (error: Exception) {
            throw untrusted ?: error
        }
    }

    private fun pump(incoming: ByteArray): ByteArray {
        val input = ByteBuffer.wrap(pending + incoming)
        val reply = ByteArrayOutputStream()
        val appBuffer = ByteBuffer.allocate(engine.session.applicationBufferSize)
        var status = engine.handshakeStatus
        if (status == HandshakeStatus.NOT_HANDSHAKING && !established) {
            engine.beginHandshake()
            status = engine.handshakeStatus
        }
        while (!established) {
            when (status) {
                HandshakeStatus.NEED_TASK -> {
                    while (true) (engine.delegatedTask ?: break).run()
                    status = engine.handshakeStatus
                }
                HandshakeStatus.NEED_WRAP -> {
                    val out = ByteBuffer.allocate(engine.session.packetBufferSize)
                    val result = engine.wrap(EMPTY.duplicate(), out)
                    reply.write(out.array(), 0, out.position())
                    if (result.status == SSLEngineResult.Status.CLOSED) throw CertificateException("handshake closed")
                    status = result.handshakeStatus
                }
                HandshakeStatus.FINISHED, HandshakeStatus.NOT_HANDSHAKING -> {
                    if (runCatching { engine.session.peerCertificates }.getOrNull().isNullOrEmpty()) {
                        throw UntrustedHeadUnitException(null)
                    }
                    established = true
                }
                else -> { // NEED_UNWRAP
                    if (!input.hasRemaining()) break
                    val result = engine.unwrap(input, appBuffer)
                    if (result.status == SSLEngineResult.Status.BUFFER_UNDERFLOW) break
                    if (result.status == SSLEngineResult.Status.CLOSED) throw CertificateException("head unit closed the handshake")
                    status = result.handshakeStatus
                }
            }
        }
        pending = ByteArray(input.remaining()).also(input::get)
        return reply.toByteArray()
    }

    override fun seal(plain: ByteArray, offset: Int, length: Int): ByteArray {
        val out = ByteBuffer.allocate(engine.session.packetBufferSize + length)
        val source = ByteBuffer.wrap(plain, offset, length)
        do {
            val result = engine.wrap(source, out)
            check(result.status == SSLEngineResult.Status.OK) { "TLS seal: ${result.status}" }
        } while (source.hasRemaining())
        return out.array().copyOf(out.position())
    }

    override fun open(record: ByteArray): ByteArray {
        val source = ByteBuffer.wrap(record)
        val out = ByteBuffer.allocate(record.size + engine.session.applicationBufferSize)
        while (source.hasRemaining()) {
            val result = engine.unwrap(source, out)
            check(result.status == SSLEngineResult.Status.OK) { "TLS open: ${result.status}" }
        }
        return out.array().copyOf(out.position())
    }

    /** Serves the one identity. The key may live in AndroidKeyStore, so it is never exported. */
    private class SingleKeyManager(private val identity: PhoneIdentity) : X509ExtendedKeyManager() {
        private fun alias(keyType: String?) = ALIAS.takeIf { keyType == identity.certificate.publicKey.algorithm }
        override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?) = alias(keyType)
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = alias(keyType)
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = alias(keyType)?.let { arrayOf(it) }
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        override fun getCertificateChain(alias: String?) = arrayOf(identity.certificate)
        override fun getPrivateKey(alias: String?) = identity.privateKey
    }

    /**
     * Accepts a head unit only by its approved fingerprint. There is no CA to check against: the
     * one car makers use is not ours to vouch for, and open-source units sign their own.
     */
    private inner class PinnedTrustManager : X509ExtendedTrustManager() {
        private fun check(chain: Array<out X509Certificate>?) {
            val fingerprint = chain?.firstOrNull()?.fingerprint()
            if (fingerprint != null && trust.isTrusted(fingerprint)) return
            untrusted = UntrustedHeadUnitException(fingerprint)
            throw CertificateException("head unit certificate not approved")
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = check(chain)
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = check(chain)
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = check(chain)
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw CertificateException("server only")
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = checkServerTrusted(chain, authType)
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = checkServerTrusted(chain, authType)
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private companion object {
        const val ALIAS = "box"
        val EMPTY: ByteBuffer = ByteBuffer.allocate(0)
    }
}
