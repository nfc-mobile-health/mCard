package com.example.mcard.crypto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.spec.RSAKeyGenParameterSpec
import java.util.Base64

/** This phone's own RSA key. Made in the Android key store (StrongBox, else TEE) and never leaves it. */
object DeviceKey {
    private const val ALIAS = "device_key"
    private val keyStore by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }

    /** Creates the key if there is none yet. Takes up to ~12 s on StrongBox: call it off the main thread. */
    fun ensure() {
        if (keyStore.containsAlias(ALIAS)) return
        try {
            generate(strongBox = true)
        } catch (e: StrongBoxUnavailableException) {
            generate(strongBox = false)
        }
    }

    /** Handle for [MCardCrypto.decryptRsa]; null before [ensure]. */
    fun privateKey(): PrivateKey? = keyStore.getKey(ALIAS, null) as PrivateKey?

    fun publicKey(): PublicKey? = keyStore.getCertificate(ALIAS)?.publicKey

    /** Base64 DER SubjectPublicKeyInfo: the public_key_b64 that tca-server's /api/register takes. */
    fun publicKeyB64(): String? = publicKey()?.encoded?.let(Base64.getEncoder()::encodeToString)

    private fun generate(strongBox: Boolean) {
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_DECRYPT)
            .setAlgorithmParameterSpec(RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4))
            // The protocol's OAEP uses SHA-1; StrongBox refuses it unless SHA-1 is authorized here.
            .setDigests(KeyProperties.DIGEST_SHA1)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
            .setIsStrongBoxBacked(strongBox)
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore").run {
            initialize(spec)
            generateKeyPair()
        }
    }
}
