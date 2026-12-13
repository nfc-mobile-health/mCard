package com.example.mcard.crypto

import android.content.Context
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.PublicKey
import java.security.interfaces.RSAPublicKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Gets this phone's certificate from tca-server at an in-person registration spot, and keeps it. */
object Registration {
    private const val PREFS = "device"
    private const val CERT_HEX = "cert_hex"

    /** This phone's certificate, or null before registration. */
    fun cert(context: Context): ByteArray? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(CERT_HEX, null)?.let(MCardCrypto::hex)

    /** Throws an exception whose message is shown to the operator. The admin token is not kept. */
    suspend fun register(context: Context, server: String, adminToken: String, deviceId: String) =
        withContext(Dispatchers.IO) {
            DeviceKey.ensure()
            val body = JSONObject()
                .put("device_id", deviceId)
                .put("role", "card")
                .put("public_key_b64", DeviceKey.publicKeyB64())
            val conn = URL(server.trim().trimEnd('/') + "/api/register").openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.connectTimeout = 10_000
                conn.readTimeout = 30_000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("Authorization", "Bearer $adminToken")
                conn.outputStream.use { it.write(body.toString().toByteArray()) }
                val ok = conn.responseCode in 200..299
                val reply = JSONObject((if (ok) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: "{}")
                if (!ok) throw IOException(reply.optString("error", "Server answered ${conn.responseCode}"))
                val certHex = reply.getString("cert_hex")
                // never trust the server's word: the cert must be CA-signed, for this role, over this phone's key
                if (!certifies(MCardCrypto.hex(certHex), DeviceKey.publicKey()!!, MCardCrypto.ROLE_CARD)) {
                    throw IOException("The server's certificate is not a valid one for this phone")
                }
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(CERT_HEX, certHex).apply()
            } finally {
                conn.disconnect()
            }
        }

    /** True if [cert] is signed by [ca], has [role] and certifies [own]. */
    fun certifies(cert: ByteArray, own: PublicKey, role: Int, ca: PublicKey = MCardCrypto.publicKey(MCardCrypto.hex(MCardCrypto.CA_MODULUS))): Boolean {
        val subject = MCardCrypto.parseCert(cert, ca, role)
        return (subject as RSAPublicKey?)?.modulus == (own as RSAPublicKey).modulus
    }
}
