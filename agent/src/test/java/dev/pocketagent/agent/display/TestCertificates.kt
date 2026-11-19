package dev.pocketagent.agent.display

import java.math.BigInteger
import java.security.KeyPair
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.security.auth.x500.X500Principal

/**
 * Minimal self-signed certificate for tests.
 *
 * Mirrors the DER writer the pairing code itself uses, so a test can produce a second certificate
 * with the *same subject* and a different key — the "fake adbd listener" from the spec — without a
 * keystore or a device.
 */
object TestCertificates {

    fun selfSigned(keys: KeyPair, subject: String): X509Certificate {
        val nameDer = X500Principal(subject).encoded
        val sha256Rsa = seq(oid("1.2.840.113549.1.1.11"), tlv(0x05, ByteArray(0)))
        val serial = BigInteger(64, java.security.SecureRandom()).abs().add(BigInteger.ONE)
        val now = System.currentTimeMillis()
        val tbs = seq(
            tlv(0xa0, integer(BigInteger.valueOf(2))),
            integer(serial),
            sha256Rsa,
            nameDer,
            seq(utcTime(Date(now - 86_400_000L)), utcTime(Date(now + 86_400_000L))),
            nameDer,
            keys.public.encoded,
        )
        val sig = Signature.getInstance("SHA256withRSA").run {
            initSign(keys.private)
            update(tbs)
            sign()
        }
        val der = seq(tbs, sha256Rsa, tlv(0x03, byteArrayOf(0) + sig))
        return CertificateFactory.getInstance("X.509")
            .generateCertificate(der.inputStream()) as X509Certificate
    }

    private fun tlv(tag: Int, body: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(tag)
        when {
            body.size < 0x80 -> out.write(body.size)
            body.size < 0x100 -> { out.write(0x81); out.write(body.size) }
            else -> { out.write(0x82); out.write(body.size shr 8); out.write(body.size and 0xff) }
        }
        out.write(body)
        return out.toByteArray()
    }

    private fun seq(vararg parts: ByteArray) = tlv(0x30, parts.reduce { a, b -> a + b })

    private fun integer(v: BigInteger): ByteArray {
        var b = v.toByteArray()
        if (b[0].toInt() and 0x80 != 0) b = byteArrayOf(0) + b
        return tlv(0x02, b)
    }

    private fun oid(dotted: String): ByteArray {
        val parts = dotted.split(".").map { it.toLong() }
        val out = java.io.ByteArrayOutputStream()
        out.write((40 * parts[0] + parts[1]).toInt())
        for (p in parts.drop(2)) {
            if (p < 128) out.write(p.toInt()) else {
                val tmp = mutableListOf<Int>()
                var v = p
                while (v > 0) { tmp.add((v and 0x7f).toInt()); v = v shr 7 }
                tmp.reverse()
                for ((i, byte) in tmp.withIndex()) {
                    out.write(byte or if (i == tmp.size - 1) 0 else 0x80)
                }
            }
        }
        return tlv(0x06, out.toByteArray())
    }

    private fun utcTime(date: Date): ByteArray {
        val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return tlv(0x17, fmt.format(date).toByteArray())
    }
}
