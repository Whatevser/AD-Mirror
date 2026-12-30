package com.admirror.app.server

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * Pure-Kotlin ASN.1 DER X.509 v3 self-signed ECDSA (P-256) TLS certificate generator.
 * Includes Subject Alternative Name (SAN) for the device LAN IP and localhost,
 * avoiding heavy external crypto dependencies while keeping APK size minimal.
 */
object SelfSignedTlsHelper {

    data class TlsBundle(
        val sslContext: SSLContext,
        val certPem: String,
        val boundIp: String
    )

    @Volatile
    private var cachedBundle: TlsBundle? = null

    @Synchronized
    fun getOrCreateTlsContext(lanIp: String): TlsBundle {
        cachedBundle?.let { if (it.boundIp == lanIp) return it }

        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        val keyPair = kpg.generateKeyPair()

        val now = System.currentTimeMillis()
        val notBefore = Date(now - 24L * 3600L * 1000L)
        val notAfter = Date(now + 365L * 24L * 3600L * 1000L)

        val certDer = buildSelfSignedX509(keyPair.public.encoded, keyPair.private, notBefore, notAfter, lanIp)
        val certFactory = CertificateFactory.getInstance("X.509")
        val cert = certFactory.generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate

        val pass = "admirror".toCharArray()
        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, null)
        ks.setKeyEntry("server", keyPair.private, pass, arrayOf(cert))

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, pass)

        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(kmf.keyManagers, null, SecureRandom())

        val b64 = android.util.Base64.encodeToString(certDer, android.util.Base64.NO_WRAP)
        val pem = buildString {
            appendLine("-----BEGIN CERTIFICATE-----")
            var i = 0
            while (i < b64.length) {
                appendLine(b64.substring(i, minOf(i + 64, b64.length)))
                i += 64
            }
            appendLine("-----END CERTIFICATE-----")
        }

        val bundle = TlsBundle(sslContext, pem, lanIp)
        cachedBundle = bundle
        return bundle
    }

    private fun buildSelfSignedX509(
        subjectPublicKeyInfoDer: ByteArray,
        privateKey: java.security.PrivateKey,
        notBefore: Date,
        notAfter: Date,
        lanIp: String
    ): ByteArray {
        val ecdsaSha256AlgId = derSequence(derOid(intArrayOf(1, 2, 840, 10045, 4, 3, 2)))

        // [0] EXPLICIT INTEGER 2 (v3)
        val version = derTagged(0xA0, derInteger(BigInteger.valueOf(2)))

        // Random positive 64-bit serial number
        val serialBytes = ByteArray(8).also { SecureRandom().nextBytes(it) }
        val serial = derInteger(BigInteger(1, serialBytes))

        // Issuer & Subject: CN=AD-Mirror
        val cnAttr = derSequence(
            derOid(intArrayOf(2, 5, 4, 3)),
            derUtf8String("AD-Mirror")
        )
        val name = derSequence(derSet(cnAttr))

        // Validity
        val validity = derSequence(derUtcTime(notBefore), derUtcTime(notAfter))

        // Extensions
        val basicConstraintsExt = derSequence(
            derOid(intArrayOf(2, 5, 29, 19)),
            derBoolean(true),
            derOctetString(derSequence())
        )
        // KeyUsage: digitalSignature (bit 0 -> 0x80 with 7 unused bits)
        val keyUsageExt = derSequence(
            derOid(intArrayOf(2, 5, 29, 15)),
            derBoolean(true),
            derOctetString(derBitString(byteArrayOf(0x80.toByte()), 7))
        )

        val sanEntries = mutableListOf<ByteArray>()
        sanEntries.add(derTagged(0x82, "localhost".toByteArray(Charsets.US_ASCII)))
        try {
            val lanBytes = InetAddress.getByName(lanIp).address
            if (lanBytes.size == 4 || lanBytes.size == 16) {
                sanEntries.add(derTagged(0x87, lanBytes))
            }
        } catch (_: Throwable) {
        }
        sanEntries.add(derTagged(0x87, byteArrayOf(127, 0, 0, 1)))

        val sanExt = derSequence(
            derOid(intArrayOf(2, 5, 29, 17)),
            derOctetString(derSequence(*sanEntries.toTypedArray()))
        )

        val extensions = derTagged(
            0xA3,
            derSequence(basicConstraintsExt, keyUsageExt, sanExt)
        )

        val tbsCertificate = derSequence(
            version,
            serial,
            ecdsaSha256AlgId,
            name,
            validity,
            name,
            subjectPublicKeyInfoDer,
            extensions
        )

        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(privateKey)
        signer.update(tbsCertificate)
        val sigBytes = signer.sign()

        return derSequence(
            tbsCertificate,
            ecdsaSha256AlgId,
            derBitString(sigBytes, 0)
        )
    }

    private fun derLength(len: Int): ByteArray {
        return when {
            len < 0x80 -> byteArrayOf(len.toByte())
            len <= 0xFF -> byteArrayOf(0x81.toByte(), len.toByte())
            len <= 0xFFFF -> byteArrayOf(0x82.toByte(), (len shr 8).toByte(), len.toByte())
            else -> byteArrayOf(0x83.toByte(), (len shr 16).toByte(), (len shr 8).toByte(), len.toByte())
        }
    }

    private fun derTagged(tag: Int, content: ByteArray): ByteArray {
        val len = derLength(content.size)
        val out = ByteArray(1 + len.size + content.size)
        out[0] = tag.toByte()
        System.arraycopy(len, 0, out, 1, len.size)
        System.arraycopy(content, 0, out, 1 + len.size, content.size)
        return out
    }

    private fun derSequence(vararg elements: ByteArray): ByteArray {
        val buf = ByteArrayOutputStream()
        for (el in elements) buf.write(el)
        return derTagged(0x30, buf.toByteArray())
    }

    private fun derSet(vararg elements: ByteArray): ByteArray {
        val buf = ByteArrayOutputStream()
        for (el in elements) buf.write(el)
        return derTagged(0x31, buf.toByteArray())
    }

    private fun derInteger(value: BigInteger): ByteArray = derTagged(0x02, value.toByteArray())

    private fun derBoolean(value: Boolean): ByteArray = derTagged(0x01, byteArrayOf(if (value) 0xFF.toByte() else 0x00))

    private fun derOctetString(data: ByteArray): ByteArray = derTagged(0x04, data)

    private fun derUtf8String(text: String): ByteArray = derTagged(0x0C, text.toByteArray(Charsets.UTF_8))

    private fun derBitString(data: ByteArray, unusedBits: Int): ByteArray {
        val body = ByteArray(data.size + 1)
        body[0] = unusedBits.toByte()
        System.arraycopy(data, 0, body, 1, data.size)
        return derTagged(0x03, body)
    }

    private fun derUtcTime(date: Date): ByteArray {
        val sdf = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return derTagged(0x17, sdf.format(date).toByteArray(Charsets.US_ASCII))
    }

    private fun derOid(nodes: IntArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(nodes[0] * 40 + nodes[1])
        for (i in 2 until nodes.size) {
            var v = nodes[i]
            val stack = IntArray(5)
            var count = 0
            stack[count++] = v and 0x7F
            v = v ushr 7
            while (v > 0) {
                stack[count++] = (v and 0x7F) or 0x80
                v = v ushr 7
            }
            for (j in count - 1 downTo 0) {
                out.write(stack[j])
            }
        }
        return derTagged(0x06, out.toByteArray())
    }
}
