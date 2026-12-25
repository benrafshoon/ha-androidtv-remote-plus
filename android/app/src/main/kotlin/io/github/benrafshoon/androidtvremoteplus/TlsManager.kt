package io.github.benrafshoon.androidtvremoteplus

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.net.ssl.SSLContext
import javax.net.ssl.X509ExtendedKeyManager
import javax.security.auth.x500.X500Principal

class TlsManager {
    val sslContext: SSLContext
    val fingerprint: String

    init {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (!keyStore.containsAlias(KEY_ALIAS)) {
            generateSelfSignedCert()
            keyStore.load(null)
        }

        val privateKey = keyStore.getKey(KEY_ALIAS, null) as PrivateKey
        val certChain = keyStore.getCertificateChain(KEY_ALIAS)
            ?.map { it as X509Certificate }
            ?.toTypedArray()
            ?: error("Missing certificate chain for $KEY_ALIAS")

        fingerprint = sha256Hex(certChain[0].encoded)

        val keyManager = object : X509ExtendedKeyManager() {
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = null
            override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = null
            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(KEY_ALIAS)
            override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = KEY_ALIAS
            override fun getCertificateChain(alias: String?) = certChain
            override fun getPrivateKey(alias: String?) = privateKey
        }

        sslContext = SSLContext.getInstance("TLS").apply {
            init(arrayOf(keyManager), null, null)
        }
    }

    private fun generateSelfSignedCert() {
        val now = Date()
        val end = Date(now.time + TEN_YEARS_MS)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_SIGN
        )
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setCertificateSubject(X500Principal("CN=AndroidTV Remote Plus"))
            .setCertificateSerialNumber(BigInteger.ONE)
            .setCertificateNotBefore(now)
            .setCertificateNotAfter(end)
            .setDigests(
                KeyProperties.DIGEST_NONE,
                KeyProperties.DIGEST_SHA256,
                KeyProperties.DIGEST_SHA384,
                KeyProperties.DIGEST_SHA512
            )
            .build()

        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE).apply {
            initialize(spec)
            generateKeyPair()
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "androidtv_remote_plus_tls_ec"
        private const val TEN_YEARS_MS = 10L * 365 * 24 * 60 * 60 * 1000

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { "%02x".format(it) }
    }
}
