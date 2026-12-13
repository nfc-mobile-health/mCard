package com.example.mcard

import com.example.mcard.TestCad.Companion.h
import com.example.mcard.TestCad.Companion.sw
import com.example.mcard.crypto.MCardCrypto
import com.example.mcard.crypto.TestPki
import com.example.mcard.protocol.MCardApduProcessor
import com.example.mcard.protocol.hexToBytes
import com.example.mcard.protocol.toHex
import com.example.mcard.storage.AddRecordResult
import com.example.mcard.storage.CardInfo
import com.example.mcard.storage.CardStore
import com.example.mcard.storage.RecordPage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class Phase3ProtocolTest {
    private val basicInfo = "104C67450741562D323034310A41736861205665726D61".hexToBytes()
    private val v = GoldenVectors
    private val ca = MCardCrypto.publicKey(h(TestPki.CA_MODULUS))

    private fun setup(block: ByteArray? = basicInfo): Pair<MCardApduProcessor, TestCad> {
        val creds = h(v.CARD_CERT) to MCardCrypto.parsePrivateKey(v.CARD_KEY_PEM)
        val p = MCardApduProcessor(InMemoryCardStore(block), { creds }, ca, requireSecureSession = true)
        return p to TestCad(p)
    }

    private suspend fun expectSw(want: Int, block: suspend () -> Unit) {
        try {
            block()
            fail("expected %04X".format(want))
        } catch (e: TestCad.CardError) {
            assertEquals("%04X".format(want), "%04X".format(e.sw))
        }
    }

    // ---- primitives against gen_vectors.py ----

    @Test
    fun primitivesMatchReference() {
        assertArrayEquals(h(v.KENC), MCardCrypto.kdf(1, h(v.HTK), h(v.N1), h(v.N2)))
        assertArrayEquals(h(v.KMAC), MCardCrypto.kdf(2, h(v.HTK), h(v.N1), h(v.N2)))
        val msg = h(v.CMAC_MSG_40)
        assertArrayEquals(h(v.CMAC_0), MCardCrypto.cmac(h(v.KMAC), msg.copyOf(0)))
        assertArrayEquals(h(v.CMAC_16), MCardCrypto.cmac(h(v.KMAC), msg.copyOf(16)))
        assertArrayEquals(h(v.CMAC_40), MCardCrypto.cmac(h(v.KMAC), msg))
        val key = MCardCrypto.parsePrivateKey(GoldenVectors.CARD_KEY_PEM)
        assertArrayEquals(h(v.OAEP_SECRET), MCardCrypto.decryptRsa(h(v.OAEP_TO_CARD), key))
    }

    @Test
    fun framesMatchReference() {
        val cad = TestCad(MCardApduProcessor(InMemoryCardStore()), kenc = h(v.KENC), kmac = h(v.KMAC))
        assertArrayEquals(h(v.CMD_GET_INFO_CTR1), cad.frame(0x00))
        assertArrayEquals(h(v.REPLY_INFO_CTR1_PLAIN), cad.open(h(v.REPLY_INFO_CTR1)))
        assertArrayEquals(h(v.CMD_ADD_RECORD_P1_01_CTR2), cad.frame(0x10, 1, 0, h(v.MAX_BLOB)))
    }

    @Test
    fun ownCertificateIsValidAndRoleChecked() {
        val own = h(GoldenVectors.CARD_CERT)
        assertNotNull(MCardCrypto.parseCert(own, ca, MCardCrypto.ROLE_CARD))
        assertNull(MCardCrypto.parseCert(own, ca, MCardCrypto.ROLE_CAD))
        assertNull(MCardCrypto.parseCert(own.copyOf().also { it[529] = (it[529] + 1).toByte() }, ca, MCardCrypto.ROLE_CARD))
    }

    // ---- protocol ----

    @Test
    fun unauthenticatedAccessReturns6982() = runBlocking {
        val (p, _) = setup()
        assertEquals("9000", p.process("00A4040006F01234567821".hexToBytes()).toHex())
        for (cmd in listOf("8000000000", "8002000000", "8010000004240E3F4900", "8012000000", "80F0000000")) {
            assertEquals(cmd, "6982", p.process(cmd.hexToBytes()).toHex())
        }
        assertEquals("6982", p.process("8026000000".hexToBytes()).toHex()) // READ_OUT with nothing to read
        assertEquals("6E00", p.process("9000000000".hexToBytes()).toHex()) // chaining only for auth
    }

    @Test
    fun handshakeOpensChannelAndDataCommandsRunInside() = runBlocking {
        val (p, cad) = setup()
        cad.select()
        cad.handshake()
        assertTrue(p.sessionOpen)
        val info = cad.secure(0x00)
        assertEquals("0101000000141000100001" + "9000", info.toHex())
        assertEquals(basicInfo.toHex() + "9000", cad.secure(0x02).toHex())
        assertEquals("0000019000", cad.secure(0x10, 1, 0, h(v.MAX_BLOB)).toHex())
        val page = cad.secure(0x12)
        assertEquals("0001000001B4" + v.MAX_BLOB + "9000", page.toHex())
        assertEquals("6D00", cad.secure(0x55).toHex()) // inner errors come back inside the channel
    }

    @Test
    fun unregisteredPhoneAnswers6985ToTheHandshake() = runBlocking {
        val p = MCardApduProcessor(InMemoryCardStore(basicInfo), credentials = { null }, requireSecureSession = true)
        val cad = TestCad(p)
        cad.select()
        expectSw(0x6985) { cad.handshake() }
        assertFalse(p.sessionOpen)
    }

    @Test
    fun badHandshakesEndWith6982AndNoSession() = runBlocking {
        val (p, cad) = setup()
        cad.select()
        expectSw(0x6982) { cad.handshake(cert = h(GoldenVectors.CARD_CERT)) } // role 02 presented as a CAD
        assertFalse(p.sessionOpen)
        expectSw(0x6982) { cad.handshake(cert = h(v.CAD_CERT).also { it[300] = (it[300] + 1).toByte() }) }
        expectSw(0x6982) { cad.handshake(n1Delta = 2) } // wrong N1+1
        assertFalse(p.sessionOpen)
        expectSw(0x6982) { cad.chained(0x24, ByteArray(256)) } // message 5 out of order
        cad.handshake() // the card recovers on a fresh AUTH_1
        assertTrue(p.sessionOpen)
    }

    @Test
    fun tamperedOrReplayedFrameEndsSessionWith6988() = runBlocking {
        val (p, cad) = setup()
        cad.select()
        cad.handshake()
        val f = cad.frame(0x00)
        assertEquals(0x9000, sw(cad.sendFrame(f)))
        assertEquals("replay", 0x6988, sw(cad.sendFrame(f)))
        assertFalse(p.sessionOpen)
        assertEquals(0x6982, sw(cad.sendFrame(cad.frame(0x00))))

        cad.handshake()
        val bad = cad.frame(0x00).also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertEquals("tamper", 0x6988, sw(cad.sendFrame(bad)))
        assertFalse(p.sessionOpen)
    }

    @Test
    fun reselectingAidClearsSession() = runBlocking {
        val (p, cad) = setup()
        cad.select()
        cad.handshake()
        cad.select()
        assertFalse(p.sessionOpen)
        expectSw(0x6982) { cad.secure(0x00) }
    }

    @Test
    fun addRecordRulesMatchApplet() = runBlocking {
        val (_, empty) = setup(block = null)
        empty.select()
        empty.handshake()
        assertEquals("6985", empty.secure(0x10, 1, 0, byteArrayOf(0x20, 1)).toHex()) // no basic info yet

        val (_, cad) = setup()
        cad.select()
        cad.handshake()
        assertEquals("6A86", cad.secure(0x10, 2, 0, byteArrayOf(0x20, 1)).toHex())
        for (i in 1..20) assertEquals("00", cad.secure(0x10, 0, 0, byteArrayOf(0x20, i.toByte())).toHex().take(2))
        assertEquals("full, P1 00", "6A84", cad.secure(0x10, 0, 0, byteArrayOf(0x20, 21)).toHex())
        assertEquals("duplicate wins over full", "0100149000", cad.secure(0x10, 0, 0, byteArrayOf(0x20, 20)).toHex())
        assertEquals("full, P1 01 evicts", "0000149000", cad.secure(0x10, 1, 0, byteArrayOf(0x20, 21)).toHex())
    }

    private class InMemoryCardStore(initial: ByteArray? = null) : CardStore {
        private var block: ByteArray? = initial
        private val records = mutableListOf<ByteArray>()

        override suspend fun getBasicInfoBlock(): ByteArray? = block

        override suspend fun writeBasicInfoBlock(block: ByteArray): Boolean {
            if (this.block != null) return false
            this.block = block
            return true
        }

        override suspend fun isBasicInfoWritten(): Boolean = block != null

        override suspend fun getCardInfo(): CardInfo = CardInfo(
            recordCount = records.size,
            freeBytes = 4096 - records.sumOf { it.size + 1 },
            basicInfoWritten = block != null,
        )

        override suspend fun addRecord(blob: ByteArray): AddRecordResult {
            if (records.firstOrNull()?.contentEquals(blob) == true) {
                return AddRecordResult(true, records.size)
            }
            records.add(0, blob.copyOf())
            while (records.size > 20 || records.sumOf { it.size + 1 } > 4096) {
                records.removeAt(records.lastIndex)
            }
            return AddRecordResult(false, records.size)
        }

        override suspend fun getRecords(startIndex: Int): RecordPage {
            if (startIndex >= records.size) return RecordPage(records.size, 0, emptyList())
            val page = mutableListOf<ByteArray>()
            var bytes = 5
            for (i in startIndex until records.size) {
                val record = records[i]
                if (bytes + record.size + 1 > 200) break
                page += record
                bytes += record.size + 1
            }
            return RecordPage(records.size, records.size - (startIndex + page.size), page)
        }
    }
}
