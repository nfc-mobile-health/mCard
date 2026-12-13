package com.example.mcard.crypto

import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

/** Primitives of the applet's Phase 3 protocol, matching mcard_cad.py and MCardApplet. */
object MCardCrypto {
    /** Compact certificate: version 01 | role | subject (16) | modulus (256) | CA signature (256). */
    const val CERT_LEN = 530
    private const val TBS_LEN = 274
    const val ROLE_CAD = 1
    const val ROLE_CARD = 2

    /** The CA this app trusts, as tca-server's GET /api/ca gives it (exponent 65537). */
    // shortcut: this is the test CA until a production CA exists; then paste its modulus here.
    const val CA_MODULUS = TestPki.CA_MODULUS

    private val secureRandom = SecureRandom()
    private val keyFactory = KeyFactory.getInstance("RSA")
    private val OAEP = OAEPParameterSpec("SHA-1", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT)

    fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    fun publicKey(modulus: ByteArray): PublicKey =
        keyFactory.generatePublic(RSAPublicKeySpec(BigInteger(1, modulus), BigInteger.valueOf(65537)))

    fun parsePrivateKey(pem: String): PrivateKey {
        val clean = pem
            .replace("-----BEGIN PRIVATE KEY-----", "")
            .replace("-----END PRIVATE KEY-----", "")
            .replace("\\s".toRegex(), "")
        return keyFactory.generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(clean)))
    }

    /** Checks length, version, role and the CA signature. Returns the subject's key, or null. */
    fun parseCert(cert: ByteArray, caKey: PublicKey, role: Int): PublicKey? {
        if (cert.size != CERT_LEN || cert[0] != 1.toByte() || cert[1] != role.toByte()) return null
        val sig = Signature.getInstance("SHA256withRSA")
        sig.initVerify(caKey)
        sig.update(cert, 0, TBS_LEN)
        if (!runCatching { sig.verify(cert, TBS_LEN, CERT_LEN - TBS_LEN) }.getOrDefault(false)) return null
        return publicKey(cert.copyOfRange(18, TBS_LEN))
    }

    fun random(size: Int): ByteArray = ByteArray(size).also(secureRandom::nextBytes)

    fun incrementNonce(nonce: ByteArray): ByteArray {
        val copy = nonce.copyOf()
        for (i in copy.size - 1 downTo 0) {
            val v = (copy[i].toInt() and 0xFF) + 1
            copy[i] = v.toByte()
            if (v <= 0xFF) break
        }
        return copy
    }

    fun encryptRsa(data: ByteArray, key: PublicKey): ByteArray = rsa(Cipher.ENCRYPT_MODE, key, data)

    fun decryptRsa(data: ByteArray, key: PrivateKey): ByteArray = rsa(Cipher.DECRYPT_MODE, key, data)

    private fun rsa(mode: Int, key: java.security.Key, data: ByteArray): ByteArray =
        Cipher.getInstance("RSA/ECB/OAEPPadding").apply { init(mode, key, OAEP) }.doFinal(data)

    /** Session key: first 16 bytes of SHA-256(label || HTK || N1 || N2); label 1 = Kenc, 2 = Kmac. */
    fun kdf(label: Int, htk: ByteArray, n1: ByteArray, n2: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(byteArrayOf(label.toByte()) + htk + n1 + n2).copyOf(16)

    fun aesEcb(key: ByteArray, block: ByteArray): ByteArray =
        Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES")) }
            .doFinal(block)

    fun cbc(key: ByteArray, iv: ByteArray, data: ByteArray, encrypt: Boolean): ByteArray =
        Cipher.getInstance("AES/CBC/NoPadding").apply {
            init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        }.doFinal(data)

    /** AES-CMAC (RFC 4493). The JDK and Android have no public CMAC. */
    fun cmac(key: ByteArray, data: ByteArray): ByteArray {
        val k1 = dbl(aesEcb(key, ByteArray(16)))
        val complete = data.isNotEmpty() && data.size % 16 == 0
        val m = if (complete) data.copyOf() else pad(data)
        val k = if (complete) k1 else dbl(k1)
        for (i in 0 until 16) m[m.size - 16 + i] = (m[m.size - 16 + i].toInt() xor k[i].toInt()).toByte()
        return cbc(key, ByteArray(16), m, true).copyOfRange(m.size - 16, m.size)
    }

    private fun dbl(b: ByteArray): ByteArray {
        val out = ByteArray(16)
        var carry = 0
        for (i in 15 downTo 0) {
            val v = ((b[i].toInt() and 0xFF) shl 1) or carry
            out[i] = v.toByte()
            carry = v ushr 8
        }
        if (carry != 0) out[15] = (out[15].toInt() xor 0x87).toByte()
        return out
    }

    /** Secure-channel block: direction (0 CAD to card, 1 card to CAD) | 11 zeros | counter (4). */
    fun smBlock(direction: Int, ctr: Int): ByteArray = ByteArray(16).also {
        it[0] = direction.toByte()
        for (i in 0 until 4) it[12 + i] = (ctr ushr (24 - 8 * i)).toByte()
    }

    fun pad(b: ByteArray): ByteArray = b + byteArrayOf(0x80.toByte()) + ByteArray(15 - b.size % 16)

    fun unpad(b: ByteArray): ByteArray? {
        var i = b.size - 1
        while (i >= 0 && b[i] == 0.toByte()) i--
        return if (i >= 0 && b[i] == 0x80.toByte()) b.copyOf(i) else null
    }
}
