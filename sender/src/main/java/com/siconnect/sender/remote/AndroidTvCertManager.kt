package com.siconnect.sender.remote

import android.annotation.SuppressLint
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.util.Calendar
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal

/**
 * Manages a persistent RSA-2048 self-signed X.509 client certificate stored in AndroidKeyStore.
 * Android TV Remote Protocol v2 pins this client certificate on the TV after initial pairing.
 */
object AndroidTvCertManager {
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "siconnect_atv_remote_v2_client"

    @Synchronized
    fun ensureCertificate(): X509Certificate {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = keyStore.getCertificate(KEY_ALIAS) as? X509Certificate
        if (existing != null && keyStore.containsAlias(KEY_ALIAS)) {
            return existing
        }

        val now = Date()
        val endCal = Calendar.getInstance().apply {
            time = now
            add(Calendar.YEAR, 20)
        }

        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_DECRYPT
        )
            .setKeySize(2048)
            .setCertificateSubject(X500Principal("CN=SiConnect Remote, O=SiConnect"))
            .setCertificateSerialNumber(BigInteger.valueOf(System.currentTimeMillis()))
            .setCertificateNotBefore(now)
            .setCertificateNotAfter(endCal.time)
            .setDigests(
                KeyProperties.DIGEST_NONE,
                KeyProperties.DIGEST_SHA1,
                KeyProperties.DIGEST_SHA256,
                KeyProperties.DIGEST_SHA384,
                KeyProperties.DIGEST_SHA512
            )
            .setSignaturePaddings(
                KeyProperties.SIGNATURE_PADDING_RSA_PKCS1,
                KeyProperties.SIGNATURE_PADDING_RSA_PSS
            )
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1)
            .build()

        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, KEYSTORE_PROVIDER)
        kpg.initialize(spec)
        kpg.generateKeyPair()

        keyStore.load(null)
        return keyStore.getCertificate(KEY_ALIAS) as X509Certificate
    }

    fun createSslContext(): SSLContext {
        ensureCertificate()
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, null)
        }

        // Android TV uses self-signed certificates verified out-of-band via the 6-hex-char pairing secret.
        @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
        val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        })

        return SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, trustAll, SecureRandom())
        }
    }

    fun extractRsaUnsignedBytes(cert: X509Certificate): Pair<ByteArray, ByteArray> {
        val rsaKey = cert.publicKey as RSAPublicKey
        return bigIntToUnsignedBytes(rsaKey.modulus) to bigIntToUnsignedBytes(rsaKey.publicExponent)
    }

    /**
     * Converts a positive BigInteger into unsigned big-endian bytes without Java's leading 0x00 sign byte.
     */
    private fun bigIntToUnsignedBytes(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        return if (raw.size > 1 && raw[0] == 0.toByte()) {
            raw.copyOfRange(1, raw.size)
        } else {
            raw
        }
    }
}
