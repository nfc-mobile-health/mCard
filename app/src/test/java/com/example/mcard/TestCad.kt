package com.example.mcard

import com.example.mcard.crypto.MCardCrypto
import com.example.mcard.crypto.TestPki
import com.example.mcard.protocol.MCardApduProcessor
import java.security.MessageDigest

/** Minimal CAD for tests: mcard_cad.Cad in Kotlin, driving the processor directly. */
class TestCad(
    private val card: MCardApduProcessor,
    private val cadCert: ByteArray = h(GoldenVectors.CAD_CERT),
    var kenc: ByteArray = byteArrayOf(),
    var kmac: ByteArray = byteArrayOf(),
) {
    class CardError(val sw: Int) : Exception("SW %04X".format(sw))

    private val cadKey = MCardCrypto.parsePrivateKey(GoldenVectors.CAD_KEY_PEM)
    private val caKey = MCardCrypto.publicKey(h(TestPki.CA_MODULUS))
    var ctr = 0

    suspend fun select() = check(sw(card.process(h("00A4040006F01234567821"))) == 0x9000)

    suspend fun chained(ins: Int, data: ByteArray): ByteArray {
        var r = byteArrayOf()
        for (off in data.indices step 200) {
            val end = minOf(off + 200, data.size)
            val last = end == data.size
            r = card.process(byteArrayOf(if (last) 0x80.toByte() else 0x90.toByte(), ins.toByte(), 0, 0, (end - off).toByte()) +
                data.copyOfRange(off, end) + if (last) byteArrayOf(0) else byteArrayOf())
            if (sw(r) != 0x9000) throw CardError(sw(r))
        }
        return r.copyOf(r.size - 2)
    }

    suspend fun readOut(total: Int): ByteArray {
        var out = byteArrayOf()
        while (out.size < total) {
            val r = card.process(byteArrayOf(0x80.toByte(), 0x26, (out.size ushr 8).toByte(), out.size.toByte(), 0))
            if (sw(r) != 0x9000) throw CardError(sw(r))
            out += r.copyOf(r.size - 2)
        }
        return out
    }

    /** The five messages. [n1Delta] 2 sends N1+2 instead of N1+1, to test the card's check. */
    suspend fun handshake(cert: ByteArray = cadCert, n1Delta: Int = 1) {
        val m2 = readOut(chained(0x20, cert).let { ((it[0].toInt() and 0xFF) shl 8) or (it[1].toInt() and 0xFF) })
        val cardKey = MCardCrypto.parseCert(m2.copyOf(530), caKey, MCardCrypto.ROLE_CARD) ?: error("card cert rejected")
        val n1 = MCardCrypto.decryptRsa(m2.copyOfRange(530, m2.size), cadKey)
        val n2 = MCardCrypto.random(16)
        var n1p = n1
        repeat(n1Delta) { n1p = MCardCrypto.incrementNonce(n1p) }
        chained(0x22, MCardCrypto.encryptRsa(n1p + n2, cardKey))
        check(MessageDigest.isEqual(MCardCrypto.decryptRsa(readOut(256), cadKey), MCardCrypto.incrementNonce(n2)))
        val htk = MCardCrypto.random(16)
        chained(0x24, MCardCrypto.encryptRsa(htk, cardKey))
        kenc = MCardCrypto.kdf(1, htk, n1, n2)
        kmac = MCardCrypto.kdf(2, htk, n1, n2)
        ctr = 0
    }

    fun frame(ins: Int, p1: Int = 0, p2: Int = 0, data: ByteArray = byteArrayOf()): ByteArray {
        ctr++
        val blk = MCardCrypto.smBlock(0, ctr)
        val c = MCardCrypto.cbc(kenc, MCardCrypto.aesEcb(kenc, blk), MCardCrypto.pad(byteArrayOf(ins.toByte(), p1.toByte(), p2.toByte()) + data), true)
        return c + MCardCrypto.cmac(kmac, blk + c)
    }

    /** Opens a card reply to the last frame. Returns data || inner SW. */
    fun open(reply: ByteArray): ByteArray {
        val blk = MCardCrypto.smBlock(1, ctr)
        val c = reply.copyOf(reply.size - 16)
        check(MessageDigest.isEqual(MCardCrypto.cmac(kmac, blk + c), reply.copyOfRange(reply.size - 16, reply.size))) { "reply MAC" }
        return MCardCrypto.unpad(MCardCrypto.cbc(kenc, MCardCrypto.aesEcb(kenc, blk), c, false))!!
    }

    suspend fun sendFrame(f: ByteArray): ByteArray = card.process(byteArrayOf(0x80.toByte(), 0xF0.toByte(), 0, 0, f.size.toByte()) + f + byteArrayOf(0))

    /** Runs an inner command in the channel. Returns data || inner SW. */
    suspend fun secure(ins: Int, p1: Int = 0, p2: Int = 0, data: ByteArray = byteArrayOf()): ByteArray {
        val r = sendFrame(frame(ins, p1, p2, data))
        if (sw(r) != 0x9000) throw CardError(sw(r))
        return open(r.copyOf(r.size - 2))
    }

    companion object {
        fun h(s: String) = MCardCrypto.hex(s)
        fun sw(r: ByteArray) = ((r[r.size - 2].toInt() and 0xFF) shl 8) or (r.last().toInt() and 0xFF)
    }
}
