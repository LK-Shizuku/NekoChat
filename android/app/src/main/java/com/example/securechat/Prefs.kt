package com.example.securechat

import android.content.Context

/**
 * Persists local identity (X25519 raw key bytes, user id, nickname, server).
 */
object Prefs {

    const val DEFAULT_SERVER = "ws://185.243.42.80:9000"

    private const val NAME = "securechat"
    private const val PRIV_KEY = "priv_key"
    private const val PUB_KEY = "pub_key"
    private const val USER_ID = "user_id"
    private const val NICKNAME = "nickname"
    private const val SERVER = "server"

    private fun sp(ctx: Context) = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    /** Returns (privateKey, publicKey) as 32 raw bytes; generates + persists if absent. */
    fun loadOrCreateKeys(ctx: Context): Pair<ByteArray, ByteArray> {
        val p = sp(ctx)
        val privB64 = p.getString(PRIV_KEY, null)
        val pubB64 = p.getString(PUB_KEY, null)
        if (privB64 != null && pubB64 != null) {
            return Crypto.b64d(privB64) to Crypto.b64d(pubB64)
        }
        val (priv, pub) = Crypto.generateKeyPair()
        p.edit()
            .putString(PRIV_KEY, Crypto.b64e(priv))
            .putString(PUB_KEY, Crypto.b64e(pub))
            .apply()
        return priv to pub
    }

    fun ownPublicKeyB64(ctx: Context): String =
        sp(ctx).getString(PUB_KEY, "") ?: ""

    fun saveIdentity(ctx: Context, userId: String, nickname: String, server: String) {
        sp(ctx).edit()
            .putString(USER_ID, userId)
            .putString(NICKNAME, nickname)
            .putString(SERVER, server)
            .apply()
    }

    fun server(ctx: Context): String =
        sp(ctx).getString(SERVER, DEFAULT_SERVER) ?: DEFAULT_SERVER

    fun saveServer(ctx: Context, server: String) {
        sp(ctx).edit().putString(SERVER, server.trim()).apply()
    }

    fun saveNickname(ctx: Context, nickname: String) {
        sp(ctx).edit().putString(NICKNAME, nickname).apply()
    }

    /** Keeps the key pair and server, but forgets userId/nickname (logout). */
    fun clearIdentity(ctx: Context) {
        sp(ctx).edit().remove(USER_ID).remove(NICKNAME).apply()
    }

    fun userId(ctx: Context): String? = sp(ctx).getString(USER_ID, null)
    fun nickname(ctx: Context): String? = sp(ctx).getString(NICKNAME, null)
}
