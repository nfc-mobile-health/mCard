package com.example.mcard

import com.example.mcard.crypto.MCardCrypto
import com.example.mcard.crypto.Registration
import com.example.mcard.crypto.TestPki
import java.security.KeyFactory
import java.security.PublicKey
import java.security.interfaces.RSAPrivateCrtKey
import java.security.spec.RSAPublicKeySpec
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RegistrationTest {
    private val own = (MCardCrypto.parsePrivateKey(GoldenVectors.CARD_KEY_PEM) as RSAPrivateCrtKey)
        .let { KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(it.modulus, it.publicExponent)) }
    private val testCa = MCardCrypto.publicKey(MCardCrypto.hex(TestPki.CA_MODULUS))
    private fun certifies(cert: ByteArray, own: PublicKey, role: Int) = Registration.certifies(cert, own, role, testCa)
    private val cert = MCardCrypto.hex(GoldenVectors.CARD_CERT)

    @Test
    fun acceptsCaSignedCertForOwnKeyAndRole() = assertTrue(certifies(cert, own, MCardCrypto.ROLE_CARD))

    @Test
    fun rejectsWrongRole() = assertFalse(certifies(cert, own, MCardCrypto.ROLE_CAD))

    @Test
    fun rejectsValidCertForAnotherKey() =
        assertFalse(certifies(MCardCrypto.hex(GoldenVectors.CAD_CERT), own, MCardCrypto.ROLE_CAD))

    @Test
    fun rejectsTamperedCert() =
        assertFalse(certifies(cert.copyOf().also { it[20] = (it[20] + 1).toByte() }, own, MCardCrypto.ROLE_CARD))
}
