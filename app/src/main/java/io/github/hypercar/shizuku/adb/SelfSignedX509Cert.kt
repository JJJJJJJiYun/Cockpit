package io.github.hypercar.shizuku.adb

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 纯 Java/Kotlin ASN.1 DER 自签名 X.509v3 证书构造器（`SHA256withRSA`）。
 * 专供 Android 11+ 无线调试 TLS 客户端身份认证使用，零第三方证书生成库依赖。
 */
internal object SelfSignedX509Cert {
    private val OID_SHA256_WITH_RSA = intArrayOf(1, 2, 840, 113549, 1, 1, 11)
    private val OID_COMMON_NAME = intArrayOf(2, 5, 4, 3)

    fun generate(
        keyPair: KeyPair,
        commonName: String = "Cockpit",
        nowMillis: Long = System.currentTimeMillis(),
        validityDays: Long = 365L * 30L,
    ): X509Certificate {
        val serial = BigInteger(63, SecureRandom()).abs().max(BigInteger.ONE)
        val notBefore = Date(nowMillis - 86_400_000L)
        val notAfter = Date(nowMillis + validityDays * 86_400_000L)

        val sigAlg = derSequence(derOid(OID_SHA256_WITH_RSA), derNull())
        val name = derSequence(
            derSet(
                derSequence(
                    derOid(OID_COMMON_NAME),
                    derUtf8String(commonName),
                ),
            ),
        )
        val validity = derSequence(derTime(notBefore), derTime(notAfter))
        val versionV3 = derExplicitTag(0, derInteger(BigInteger.valueOf(2)))
        val spki = keyPair.public.encoded

        val tbs = derSequence(
            versionV3,
            derInteger(serial),
            sigAlg,
            name,
            validity,
            name,
            spki,
        )

        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(keyPair.private)
        signer.update(tbs)
        val signatureBytes = signer.sign()

        val certDer = derSequence(
            tbs,
            sigAlg,
            derBitString(signatureBytes),
        )

        val cf = CertificateFactory.getInstance("X.509")
        return cf.generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
    }

    private fun derSequence(vararg elements: ByteArray): ByteArray = derWrap(0x30, concat(*elements))

    private fun derSet(vararg elements: ByteArray): ByteArray = derWrap(0x31, concat(*elements))

    private fun derExplicitTag(tagNumber: Int, inner: ByteArray): ByteArray = derWrap(0xA0 or tagNumber, inner)

    private fun derNull(): ByteArray = byteArrayOf(0x05, 0x00)

    private fun derInteger(value: BigInteger): ByteArray = derWrap(0x02, value.toByteArray())

    private fun derUtf8String(text: String): ByteArray = derWrap(0x0C, text.toByteArray(StandardCharsets.UTF_8))

    private fun derBitString(bytes: ByteArray): ByteArray {
        val payload = ByteArray(bytes.size + 1)
        payload[0] = 0x00 // 0 unused bits
        System.arraycopy(bytes, 0, payload, 1, bytes.size)
        return derWrap(0x03, payload)
    }

    private fun derOid(arcs: IntArray): ByteArray {
        require(arcs.size >= 2)
        val out = ByteArrayOutputStream()
        out.write(arcs[0] * 40 + arcs[1])
        for (i in 2 until arcs.size) {
            var v = arcs[i]
            val stack = IntArray(5)
            var len = 0
            stack[len++] = v and 0x7F
            v = v ushr 7
            while (v > 0) {
                stack[len++] = (v and 0x7F) or 0x80
                v = v ushr 7
            }
            for (j in len - 1 downTo 0) out.write(stack[j])
        }
        return derWrap(0x06, out.toByteArray())
    }

    private fun derTime(date: Date): ByteArray {
        // RFC 5280: 1950..2049 -> UTCTime (0x17); >= 2050 -> GeneralizedTime (0x18).
        val yearFmt = SimpleDateFormat("yyyy", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val year = yearFmt.format(date).toInt()
        return if (year in 1950..2049) {
            val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            derWrap(0x17, fmt.format(date).toByteArray(StandardCharsets.US_ASCII))
        } else {
            val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            derWrap(0x18, fmt.format(date).toByteArray(StandardCharsets.US_ASCII))
        }
    }

    private fun derWrap(tag: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(body.size + 6)
        out.write(tag)
        val len = body.size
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
        out.write(body)
        return out.toByteArray()
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val total = parts.sumOf { it.size }
        val out = ByteArray(total)
        var pos = 0
        for (p in parts) {
            System.arraycopy(p, 0, out, pos, p.size)
            pos += p.size
        }
        return out
    }
}
