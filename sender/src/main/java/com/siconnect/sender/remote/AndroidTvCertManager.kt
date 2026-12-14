package com.siconnect.sender.remote

import android.annotation.SuppressLint
import android.content.Context
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Generates and persists a standard software RSA-2048 self-signed X.509 v3 client certificate
 * (with BasicConstraints + SubjectAlternativeName matching `androidtvremote2`) in a private
 * PKCS#12 file inside `context.filesDir`.
 */
object AndroidTvCertManager {
    private const val KEYSTORE_FILE_NAME = "atv_remote_client_v3.p12"
    private const val KEY_ALIAS = "siconnect_atv_client"
    private val STORE_PASSWORD = "siconnect_atv_p12_pass".toCharArray()

    @Synchronized
    fun ensureKeyStore(context: Context): KeyStore {
        val file = File(context.applicationContext.filesDir, KEYSTORE_FILE_NAME)
        val ks = KeyStore.getInstance("PKCS12")

        if (file.exists() && file.length() > 0L) {
            try {
                FileInputStream(file).use { fis ->
                    ks.load(fis, STORE_PASSWORD)
                }
                if (ks.containsAlias(KEY_ALIAS) && ks.getCertificate(KEY_ALIAS) is X509Certificate) {
                    return ks
                }
            } catch (_: Exception) {
                file.delete()
            }
        }

        val kpg = KeyPairGenerator.getInstance("RSA").apply {
            initialize(2048, SecureRandom())
        }
        val keyPair = kpg.generateKeyPair()
        val cert = buildSelfSignedX509Certificate(keyPair)

        ks.load(null, STORE_PASSWORD)
        ks.setKeyEntry(KEY_ALIAS, keyPair.private, STORE_PASSWORD, arrayOf(cert))
        FileOutputStream(file).use { fos ->
            ks.store(fos, STORE_PASSWORD)
        }
        return ks
    }

    fun ensureCertificate(context: Context): X509Certificate {
        val ks = ensureKeyStore(context)
        return ks.getCertificate(KEY_ALIAS) as X509Certificate
    }

    fun createSslContext(context: Context): SSLContext {
        val ks = ensureKeyStore(context)
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(ks, STORE_PASSWORD)
        }

        // Android TV uses self-signed certificates verified out-of-band via the pairing secret.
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

    private fun bigIntToUnsignedBytes(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        return if (raw.size > 1 && raw[0] == 0.toByte()) {
            raw.copyOfRange(1, raw.size)
        } else {
            raw
        }
    }

    /**
     * Pure-DER X.509 v3 self-signed certificate generator matching androidtvremote2's
     * certificate_generator.py (CN=atvremote, BasicConstraints ca=true pathLen=0, SAN DNS=atvremote).
     */
    private fun buildSelfSignedX509Certificate(keyPair: KeyPair): X509Certificate {
        // sha256WithRSAEncryption OID 1.2.840.113549.1.1.11 + NULL
        val sha256WithRsaAlgId = derSequence(
            byteArrayOf(
                0x06, 0x09,
                0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B
            ),
            byteArrayOf(0x05, 0x00)
        )

        val dnName = derSequence(
            // CN = atvremote (OID 2.5.4.3)
            derSet(
                derSequence(
                    byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03),
                    derUtf8String("atvremote")
                )
            )
        )

        // Wide validity window (2020-01-01 to 2049-12-31) immune to TV Box RTC clock drift
        val validity = derSequence(
            derUtcTime("200101000000Z"),
            derUtcTime("491231235959Z")
        )

        val serialBytes = ByteArray(8).apply { SecureRandom().nextBytes(this) }
        val serial = BigInteger(1, serialBytes)

        // [0] EXPLICIT INTEGER 2 (X.509 v3)
        val versionV3 = derTagged(0xA0, derInteger(BigInteger.valueOf(2)))

        // Extension 1: BasicConstraints (OID 2.5.29.19) -> SEQUENCE { BOOLEAN TRUE, INTEGER 0 }
        val basicConstraintsValue = derSequence(
            byteArrayOf(0x01, 0x01, 0xFF.toByte()),
            derInteger(BigInteger.ZERO)
        )
        val basicConstraintsExt = derSequence(
            byteArrayOf(0x06, 0x03, 0x55, 0x1D, 0x13),
            derOctetString(basicConstraintsValue)
        )

        // Extension 2: SubjectAlternativeName (OID 2.5.29.17) -> SEQUENCE { [2] IMPLICIT "atvremote" }
        val sanValue = derSequence(
            derTagged(0x82, "atvremote".toByteArray(StandardCharsets.US_ASCII))
        )
        val sanExt = derSequence(
            byteArrayOf(0x06, 0x03, 0x55, 0x1D, 0x11),
            derOctetString(sanValue)
        )

        // [3] EXPLICIT SEQUENCE OF Extension
        val extensions = derTagged(0xA3, derSequence(basicConstraintsExt, sanExt))

        val tbsCert = derSequence(
            versionV3,
            derInteger(serial),
            sha256WithRsaAlgId,
            dnName, // issuer
            validity,
            dnName, // subject
            keyPair.public.encoded,
            extensions
        )

        val signatureBytes = Signature.getInstance("SHA256withRSA").run {
            initSign(keyPair.private)
            update(tbsCert)
            sign()
        }

        val fullCertDer = derSequence(
            tbsCert,
            sha256WithRsaAlgId,
            derBitString(signatureBytes)
        )

        return CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(fullCertDer)) as X509Certificate
    }

    private fun derSequence(vararg items: ByteArray): ByteArray = derTagged(0x30, concat(*items))
    private fun derSet(vararg items: ByteArray): ByteArray = derTagged(0x31, concat(*items))
    private fun derInteger(value: BigInteger): ByteArray = derTagged(0x02, value.toByteArray())
    private fun derOctetString(bytes: ByteArray): ByteArray = derTagged(0x04, bytes)
    private fun derUtf8String(value: String): ByteArray =
        derTagged(0x0C, value.toByteArray(StandardCharsets.UTF_8))

    private fun derUtcTime(value: String): ByteArray =
        derTagged(0x17, value.toByteArray(StandardCharsets.US_ASCII))

    private fun derBitString(bytes: ByteArray): ByteArray {
        val payload = ByteArray(bytes.size + 1)
        payload[0] = 0x00 // 0 unused bits
        System.arraycopy(bytes, 0, payload, 1, bytes.size)
        return derTagged(0x03, payload)
    }

    private fun derTagged(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(content.size + 6)
        out.write(tag)
        val len = content.size
        when {
            len < 0x80 -> out.write(len)
            len <= 0xFF -> {
                out.write(0x81)
                out.write(len)
            }
            len <= 0xFFFF -> {
                out.write(0x82)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(0x83)
                out.write((len ushr 16) and 0xFF)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
        }
        out.write(content)
        return out.toByteArray()
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val total = parts.sumOf { it.size }
        val out = ByteArray(total)
        var offset = 0
        for (p in parts) {
            System.arraycopy(p, 0, out, offset, p.size)
            offset += p.size
        }
        return out
    }
}
