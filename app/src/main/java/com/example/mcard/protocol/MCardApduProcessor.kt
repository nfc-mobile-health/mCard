package com.example.mcard.protocol

import com.example.mcard.crypto.MCardCrypto
import com.example.mcard.crypto.TestPki
import com.example.mcard.storage.CardStore
import com.example.mcard.storage.MCardStore
import java.io.ByteArrayOutputStream
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey

/**
 * The smCard side of the protocol. Phase 3 follows MCardApplet byte for byte (handshake INS
 * 20 22 24 26, channel INS F0); only the record limits differ (20 records, 4,096 bytes).
 */
class MCardApduProcessor(
    private val store: CardStore,
    /** This phone's certificate and key, read at each handshake; null until the phone is registered. */
    private val credentials: () -> Pair<ByteArray, PrivateKey>? =
        { MCardCrypto.hex(TestPki.CARD_CERT) to MCardCrypto.parsePrivateKey(TestPki.CARD_KEY_PEM) },
    private val caKey: PublicKey = MCardCrypto.publicKey(MCardCrypto.hex(TestPki.CA_MODULUS)),
    /** false lets Phase 1 and 2 tests send data commands in the clear; the HCE service sets true. */
    var requireSecureSession: Boolean = false,
) {
    private var state = ST_IDLE
    private val rx = ByteArrayOutputStream()
    private var out = byteArrayOf()
    private var cadKey: PublicKey? = null
    private var cardCert = byteArrayOf()
    private var cardKey: PrivateKey? = null
    private var n1 = byteArrayOf()
    private var n2 = byteArrayOf()
    private var kenc = byteArrayOf()
    private var kmac = byteArrayOf()
    private var ctr = 0

    val sessionOpen: Boolean get() = state == ST_SESSION

    fun resetSession() {
        state = ST_IDLE
        rx.reset()
        out = byteArrayOf()
        cadKey = null
        cardCert = byteArrayOf()
        cardKey = null
        n1 = byteArrayOf()
        n2 = byteArrayOf()
        kenc = byteArrayOf()
        kmac = byteArrayOf()
        ctr = 0
    }

    suspend fun process(command: ByteArray): ByteArray {
        if (isSelect(command)) {
            resetSession()
            return status(SW_SUCCESS)
        }
        if (command.size < 4) return status(SW_WRONG_LENGTH)
        val cla = command[0].toInt() and 0xFF
        val ins = command[1].toInt() and 0xFF
        val isAuth = ins == INS_AUTH1 || ins == INS_AUTH2 || ins == INS_AUTH3
        if (cla != CLA && !(cla == CLA_CHAIN && isAuth)) return status(SW_CLA_NOT_SUPPORTED)
        return try {
            when (ins) {
                INS_AUTH1, INS_AUTH2, INS_AUTH3 -> auth(ins, cla == CLA, body(command) ?: return fail())
                INS_READ_OUT -> readOut(command)
                INS_SECURE -> secure(body(command) ?: return smFail())
                INS_GET_INFO, INS_GET_BASIC_INFO, INS_ADD_RECORD, INS_GET_RECORDS ->
                    if (requireSecureSession) status(SW_NO_SECURE_SESSION) else processDataCommand(ins, command)
                else -> status(SW_INS_NOT_SUPPORTED)
            }
        } catch (_: GeneralSecurityException) {
            fail() // like the applet: a decryption or key error never tells the caller why
        }
    }

    private fun body(command: ByteArray): ByteArray? {
        if (command.size < 5) return null
        val lc = command[4].toInt() and 0xFF
        return if (command.size < 5 + lc) null else command.copyOfRange(5, 5 + lc)
    }

    /** Any authentication failure: forget everything, answer 6982 and nothing more. */
    private fun fail(): ByteArray {
        resetSession()
        return status(SW_NO_SECURE_SESSION)
    }

    private fun smFail(): ByteArray {
        resetSession()
        return status(SW_SM_ERROR)
    }

    /** Messages 1, 3 and 5, each possibly chained (CLA 90 while more follows, CLA 80 on the last). */
    private fun auth(ins: Int, last: Boolean, chunk: ByteArray): ByteArray {
        val want = when (ins) {
            INS_AUTH1 -> ST_IDLE
            INS_AUTH2 -> ST_M2
            else -> ST_M4
        }
        if (ins == INS_AUTH1 && rx.size() == 0) {
            // like the applet's 6985: not secret, it tells the reader this phone is not registered yet
            val (cert, key) = credentials() ?: return status(SW_CONDITIONS_NOT_SATISFIED)
            resetSession() // a new AUTH_1 ends any session
            cardCert = cert
            cardKey = key
        } else if (state != want) return fail()
        val total = if (ins == INS_AUTH1) MCardCrypto.CERT_LEN else RSA_LEN
        rx.write(chunk)
        val end = rx.size()
        if (chunk.isEmpty() || end > total || last != (end == total)) return fail()
        if (!last) return status(SW_SUCCESS)
        val msg = rx.toByteArray()
        rx.reset()
        when (ins) {
            INS_AUTH1 -> {
                val key = MCardCrypto.parseCert(msg, caKey, MCardCrypto.ROLE_CAD) ?: return fail()
                cadKey = key
                n1 = MCardCrypto.random(16)
                out = cardCert + MCardCrypto.encryptRsa(n1, key)                  // message 2
                state = ST_M2
            }
            INS_AUTH2 -> {
                val p = MCardCrypto.decryptRsa(msg, cardKey ?: return fail())
                if (p.size != 32 || !MessageDigest.isEqual(p.copyOf(16), MCardCrypto.incrementNonce(n1))) return fail()
                n2 = p.copyOfRange(16, 32)
                out = MCardCrypto.encryptRsa(MCardCrypto.incrementNonce(n2), cadKey ?: return fail()) // message 4
                state = ST_M4
            }
            else -> {
                val htk = MCardCrypto.decryptRsa(msg, cardKey ?: return fail())
                if (htk.size != 16) return fail()
                // keys derive from HTK, N1 and N2: a substituted HTK is useless without the nonces
                kenc = MCardCrypto.kdf(1, htk, n1, n2)
                kmac = MCardCrypto.kdf(2, htk, n1, n2)
                n1 = byteArrayOf()
                n2 = byteArrayOf()
                out = byteArrayOf()
                ctr = 0
                state = ST_SESSION
                return status(SW_SUCCESS)
            }
        }
        return out.size.u16be().plusStatus(SW_SUCCESS)
    }

    /** Message 2 (certificate + E(N1)) or 4 (E(N2+1)), read in pages from offset P1 P2. */
    private fun readOut(command: ByteArray): ByteArray {
        if (state != ST_M2 && state != ST_M4) return status(SW_NO_SECURE_SESSION)
        val off = ((command[2].toInt() and 0xFF) shl 8) or (command[3].toInt() and 0xFF)
        if (off >= out.size) return status(SW_WRONG_P1P2)
        return out.copyOfRange(off, minOf(off + PAGE, out.size)).plusStatus(SW_SUCCESS)
    }

    /**
     * INS F0: data = ciphertext || CMAC. Inner plaintext = INS P1 P2 data, padded 80 00...
     * IV = AES(Kenc, direction | zeros | counter), MAC = CMAC(Kmac, that block || ciphertext).
     * The reply is ciphertext(data || SW) || CMAC, the same way with direction 1.
     */
    private suspend fun secure(frame: ByteArray): ByteArray {
        if (state != ST_SESSION) return status(SW_NO_SECURE_SESSION)
        val clen = frame.size - 16
        if (clen < 16 || clen % 16 != 0 || clen > 192) return smFail()
        ctr++
        if (ctr == 0) return smFail() // counter never reused
        val blk = MCardCrypto.smBlock(0, ctr)
        val c = frame.copyOf(clen)
        if (!MessageDigest.isEqual(MCardCrypto.cmac(kmac, blk + c), frame.copyOfRange(clen, frame.size))) return smFail()
        val p = MCardCrypto.unpad(MCardCrypto.cbc(kenc, MCardCrypto.aesEcb(kenc, blk), c, false))
            ?.takeIf { it.size >= 3 } ?: return smFail()
        // rebuild a plain APDU so the data handlers below run unchanged
        val data = p.copyOfRange(3, p.size)
        val inner = byteArrayOf(CLA.toByte(), p[0], p[1], p[2]) +
            (if (data.isEmpty()) byteArrayOf() else byteArrayOf(data.size.toByte()) + data) + byteArrayOf(0x00)
        val reply = processDataCommand(p[0].toInt() and 0xFF, inner)
        val rb = MCardCrypto.smBlock(1, ctr)
        val rc = MCardCrypto.cbc(kenc, MCardCrypto.aesEcb(kenc, rb), MCardCrypto.pad(reply), true)
        return (rc + MCardCrypto.cmac(kmac, rb + rc)).plusStatus(SW_SUCCESS)
    }

    private suspend fun processDataCommand(ins: Int, command: ByteArray): ByteArray = when (ins) {
        INS_GET_INFO -> getInfo(command)
        INS_GET_BASIC_INFO -> getBasicInfo(command)
        INS_ADD_RECORD -> addRecord(command)
        INS_GET_RECORDS -> getRecords(command)
        else -> status(SW_INS_NOT_SUPPORTED)
    }

    private suspend fun getInfo(command: ByteArray): ByteArray {
        if (!isCase2(command)) return status(SW_WRONG_LENGTH)
        if (!hasZeroP1P2(command)) return status(SW_WRONG_P1P2)

        val info = store.getCardInfo()
        val data = byteArrayOf(
            API_VERSION,
            RECORD_FORMAT_VERSION,
        ) +
            info.recordCount.u16be() +
            MAX_RECORD_COUNT.u16be() +
            RING_SIZE_BYTES.u16be() +
            info.freeBytes.u16be() +
            byteArrayOf(if (info.basicInfoWritten) 1 else 0)
        return data.plusStatus(SW_SUCCESS)
    }

    private suspend fun getBasicInfo(command: ByteArray): ByteArray {
        if (!isCase2(command)) return status(SW_WRONG_LENGTH)
        if (!hasZeroP1P2(command)) return status(SW_WRONG_P1P2)
        val block = store.getBasicInfoBlock() ?: return status(SW_DATA_NOT_FOUND)
        return block.plusStatus(SW_SUCCESS)
    }

    private suspend fun addRecord(command: ByteArray): ByteArray {
        if (command.size < 6) return status(SW_WRONG_LENGTH)
        val length = command[4].toInt() and 0xFF
        if (length !in 1..MAX_RECORD_LENGTH || command.size != length + 6 || command.last() != 0x00.toByte()) {
            return status(SW_WRONG_LENGTH)
        }
        val p1 = command[2].toInt() and 0xFF // 00 = refuse when full, 01 = drop the oldest
        if (p1 > 1 || command[3] != 0x00.toByte()) return status(SW_WRONG_P1P2)
        if (!store.isBasicInfoWritten()) return status(SW_CONDITIONS_NOT_SATISFIED)
        val blob = command.copyOfRange(5, 5 + length)
        if ((blob[0].toInt() ushr 5) != RECORD_FORMAT_VERSION.toInt()) return status(SW_INCORRECT_DATA)
        if (p1 == 0) {
            val info = store.getCardInfo()
            val full = info.recordCount >= MAX_RECORD_COUNT || info.freeBytes < length + 1
            // "already stored" is checked first, as on the applet: it overwrites nothing
            if (full && store.getRecords(0).records.firstOrNull()?.contentEquals(blob) != true) return status(SW_CARD_FULL)
        }

        val result = store.addRecord(blob)
        return byteArrayOf(if (result.alreadyStored) 1 else 0) +
            result.recordCount.u16be() +
            SW_SUCCESS.u16be()
    }

    private suspend fun getRecords(command: ByteArray): ByteArray {
        if (!isCase2(command)) return status(SW_WRONG_LENGTH)
        val startIndex = ((command[2].toInt() and 0xFF) shl 8) or (command[3].toInt() and 0xFF)
        val page = store.getRecords(startIndex)
        var data = page.totalCount.u16be() + page.remainingCount.u16be() + byteArrayOf(page.records.size.toByte())
        page.records.forEach { blob ->
            data += byteArrayOf(blob.size.toByte()) + blob
        }
        return data.plusStatus(SW_SUCCESS)
    }

    private fun isCase2(command: ByteArray): Boolean =
        command.size == 5 && command[4] == 0x00.toByte()

    private fun hasZeroP1P2(command: ByteArray): Boolean =
        (command[2].toInt() and 0xFF) == 0 && (command[3].toInt() and 0xFF) == 0

    private fun isSelect(command: ByteArray): Boolean {
        if (command.size != 11) return false
        if ((command[0].toInt() and 0xFF) != 0x00) return false
        if ((command[1].toInt() and 0xFF) != 0xA4) return false
        if ((command[2].toInt() and 0xFF) != 0x04) return false
        if ((command[3].toInt() and 0xFF) != 0x00) return false
        if ((command[4].toInt() and 0xFF) != AID.size) return false
        return command.copyOfRange(5, 5 + AID.size).contentEquals(AID)
    }

    private fun status(sw: Int): ByteArray = byteArrayOf().plusStatus(sw)

    companion object {
        private const val CLA = 0x80
        private const val INS_GET_INFO = 0x00
        private const val INS_GET_BASIC_INFO = 0x02
        private const val INS_ADD_RECORD = 0x10
        private const val INS_GET_RECORDS = 0x12

        private const val CLA_CHAIN = 0x90
        private const val INS_AUTH1 = 0x20
        private const val INS_AUTH2 = 0x22
        private const val INS_AUTH3 = 0x24
        private const val INS_READ_OUT = 0x26
        private const val INS_SECURE = 0xF0
        private const val RSA_LEN = 256
        private const val PAGE = 200

        private const val ST_IDLE = 0
        private const val ST_M2 = 1
        private const val ST_M4 = 2
        private const val ST_SESSION = 3

        private const val SW_SUCCESS = 0x9000
        private const val SW_WRONG_LENGTH = 0x6700
        private const val SW_NO_SECURE_SESSION = 0x6982
        private const val SW_SM_ERROR = 0x6988
        private const val SW_CONDITIONS_NOT_SATISFIED = 0x6985
        private const val SW_INCORRECT_DATA = 0x6A80
        private const val SW_CARD_FULL = 0x6A84
        private const val SW_WRONG_P1P2 = 0x6A86
        private const val SW_DATA_NOT_FOUND = 0x6A88
        private const val SW_INS_NOT_SUPPORTED = 0x6D00
        private const val SW_CLA_NOT_SUPPORTED = 0x6E00

        private const val API_VERSION = 0x01.toByte()
        private const val RECORD_FORMAT_VERSION = 0x01.toByte()
        private const val MAX_RECORD_COUNT = MCardStore.MAX_RECORD_COUNT
        private const val RING_SIZE_BYTES = MCardStore.RING_SIZE_BYTES
        private const val MAX_RECORD_LENGTH = 180
        private val AID = "F01234567821".hexToBytes()
    }
}
