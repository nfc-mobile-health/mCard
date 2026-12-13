package com.example.mcard

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.mcard.crypto.MCardCrypto
import com.example.mcard.crypto.DeviceKey
import java.math.BigInteger
import java.security.KeyFactory
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeviceKeyTest {
    @Test
    fun keyStoreKeyDecryptsWhatAPeerEncrypts() {
        DeviceKey.ensure()
        val spki = Base64.getDecoder().decode(DeviceKey.publicKeyB64())
        val pub = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(spki)) as RSAPublicKey
        // tca-server only certifies RSA-2048 with e = 65537
        assertEquals(2048, pub.modulus.bitLength())
        assertEquals(BigInteger.valueOf(65537), pub.publicExponent)

        val secret = MCardCrypto.random(16)
        assertArrayEquals(secret, MCardCrypto.decryptRsa(MCardCrypto.encryptRsa(secret, pub), DeviceKey.privateKey()!!))
    }
}
