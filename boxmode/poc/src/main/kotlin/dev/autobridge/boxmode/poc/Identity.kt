package dev.autobridge.boxmode.poc

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.autobridge.boxmode.session.HeadUnitTrust
import dev.autobridge.boxmode.session.PhoneIdentity
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Calendar
import javax.security.auth.x500.X500Principal

/** This phone's own key, made on first use and kept in AndroidKeyStore, which never gives it out. */
object Identity {
    private const val ALIAS = "box-mode-identity"
    private const val STORE = "AndroidKeyStore"

    /** Slow the first time (RSA key generation): call off the main thread. */
    @Synchronized
    fun load(): PhoneIdentity {
        val store = KeyStore.getInstance(STORE).apply { load(null) }
        if (!store.containsAlias(ALIAS)) {
            val until = Calendar.getInstance().apply { add(Calendar.YEAR, 10) }.time
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, STORE).run {
                initialize(
                    KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                        .setKeySize(2048)
                        .setCertificateSubject(X500Principal("CN=AutoBridge Box"))
                        .setCertificateSerialNumber(BigInteger.ONE)
                        .setCertificateNotAfter(until)
                        // TLS hashes the handshake itself, hence NONE; the rest are for the TLS stack's choice.
                        .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                        .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .build()
                )
                generateKeyPair()
            }
        }
        return PhoneIdentity(store.getKey(ALIAS, null) as PrivateKey, store.getCertificate(ALIAS) as X509Certificate)
    }
}

/** The head units the user approved on the phone. */
class ApprovedHeadUnits(context: Context) : HeadUnitTrust {
    private val store = context.getSharedPreferences("head_units", Context.MODE_PRIVATE)
    override fun isTrusted(fingerprint: String) = store.contains(fingerprint)
    fun approve(fingerprint: String) = store.edit().putBoolean(fingerprint, true).apply()
}
