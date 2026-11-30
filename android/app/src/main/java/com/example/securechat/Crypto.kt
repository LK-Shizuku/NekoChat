package com.example.securechat

import android.util.Base64
import org.bouncycastle.math.ec.rfc7748.X25519
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-end encryption primitives.
 *
 * X25519 (Bouncy Castle) + HKDF-SHA256 + AES-256-GCM, byte-compatible with the
 * Python reference (server/test_client.py):
 *
 *   shared = X25519(myPriv, peerPub)   (RFC 7748, little-endian)
 *   key    = HKDF-SHA256(salt=0^32, info="secure-chat-v1", 32 bytes)
 *   msg    = AES-256-GCM(12-byte nonce, aad="from|to") -> ct||tag
 */
object Crypto {

    const val INFO = "secure-chat-v1"
    const val NONCE_LEN = 12
    const val KEY_LEN = 32
    const val KEY_SIZE = 32

    // ---- base64 (standard, padded; matches Python's base64.b64encode) ----

    fun b64e(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
    fun b64d(text: String): ByteArray = Base64.decode(text, Base64.NO_WRAP)

    // ---- X25519 key pair (raw 32-byte little-endian values) ----

    /** Returns (privateKey, publicKey), each 32 raw bytes. */
    fun generateKeyPair(): Pair<ByteArray, ByteArray> {
        val priv = ByteArray(KEY_SIZE).also { SecureRandom().nextBytes(it) }
        clampScalar(priv)
        val pub = ByteArray(KEY_SIZE)
        X25519.scalarMultBase(priv, 0, pub, 0)
        return priv to pub
    }

    /** X25519 shared secret -> HKDF-SHA256 -> AES-256 key. */
    fun deriveSharedKey(priv: ByteArray, peerPub: ByteArray): ByteArray {
        require(priv.size == KEY_SIZE) { "private key must be 32 bytes" }
        require(peerPub.size == KEY_SIZE) { "public key must be 32 bytes" }
        val shared = ByteArray(KEY_SIZE)
        X25519.scalarMult(priv, 0, peerPub, 0, shared, 0)
        return hkdfSha256(shared, ByteArray(KEY_LEN), INFO.toByteArray(Charsets.UTF_8), KEY_LEN)
    }

    /** RFC 7748 scalar clamping (same as Python's cryptography does internally). */
    private fun clampScalar(k: ByteArray) {
        k[0] = (k[0].toInt() and 0xF8).toByte()   // clear low 3 bits
        k[31] = (k[31].toInt() and 0x7F).toByte() // clear top bit
        k[31] = (k[31].toInt() or 0x40).toByte()  // set second-top bit
    }

    // ---- HKDF-SHA256 (RFC 5869) ----

    /** Salt of 32 zero bytes matches Python's salt=None. */
    private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, len: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)

        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val out = ByteArray(len)
        var t = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < len) {
            mac.reset()
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            val n = minOf(t.size, len - offset)
            System.arraycopy(t, 0, out, offset, n)
            offset += n
            counter++
        }
        return out
    }

    // ---- AES-256-GCM ----

    /** Returns (nonce, ciphertext||tag). */
    fun encrypt(key: ByteArray, plaintext: ByteArray, aad: ByteArray): Pair<ByteArray, ByteArray> {
        val nonce = ByteArray(NONCE_LEN).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        val ct = cipher.doFinal(plaintext) // ciphertext followed by 16-byte tag
        return nonce to ct
    }

    fun decrypt(key: ByteArray, nonce: ByteArray, ciphertextWithTag: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        return cipher.doFinal(ciphertextWithTag)
    }
}
