package com.example.securechat

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** A single locally-stored chat message (already decrypted plaintext). */
data class ChatMessage(
    val text: String,
    val mine: Boolean,
    val ts: Long,
    val sender: String = "",
)

/**
 * Local storage (SQLite, on the client only):
 *  - `messages`: chat history (1:1 by peer_id, group by group_id), plaintext after
 *    local decryption; never uploaded to the server.
 *  - `contacts`: people this device has chatted with, so they stay visible in the
 *    contact list even when offline.
 */
class ChatDb(context: Context) : SQLiteOpenHelper(
    context.applicationContext, "chat.db", null, 2
) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE messages (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "peer_id TEXT NOT NULL," +
                "text TEXT NOT NULL," +
                "mine INTEGER NOT NULL," +
                "ts INTEGER NOT NULL," +
                "sender TEXT NOT NULL DEFAULT '')"
        )
        db.execSQL(
            "CREATE TABLE contacts (" +
                "user_id TEXT PRIMARY KEY," +
                "nickname TEXT NOT NULL," +
                "public_key TEXT NOT NULL)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE messages ADD COLUMN sender TEXT NOT NULL DEFAULT ''")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS contacts (" +
                    "user_id TEXT PRIMARY KEY," +
                    "nickname TEXT NOT NULL," +
                    "public_key TEXT NOT NULL)"
            )
        }
    }

    fun insert(
        peerId: String,
        text: String,
        mine: Boolean,
        ts: Long = System.currentTimeMillis(),
        sender: String = "",
    ) {
        writableDatabase.execSQL(
            "INSERT INTO messages (peer_id, text, mine, ts, sender) VALUES (?,?,?,?,?)",
            arrayOf(peerId, text, if (mine) 1 else 0, ts, sender)
        )
    }

    fun list(peerId: String): List<ChatMessage> {
        val out = mutableListOf<ChatMessage>()
        readableDatabase.rawQuery(
            "SELECT text, mine, ts, sender FROM messages WHERE peer_id=? ORDER BY id ASC",
            arrayOf(peerId)
        ).use { c ->
            while (c.moveToNext()) {
                out.add(ChatMessage(c.getString(0), c.getInt(1) == 1, c.getLong(2), c.getString(3)))
            }
        }
        return out
    }

    fun deleteMessages(peerId: String) {
        writableDatabase.execSQL("DELETE FROM messages WHERE peer_id=?", arrayOf(peerId))
    }

    fun upsertContact(userId: String, nickname: String, publicKey: String) {
        writableDatabase.execSQL(
            "INSERT OR REPLACE INTO contacts (user_id, nickname, public_key) VALUES (?,?,?)",
            arrayOf(userId, nickname, publicKey)
        )
    }

    fun listContacts(): List<Contact> {
        val out = mutableListOf<Contact>()
        readableDatabase.rawQuery(
            "SELECT user_id, nickname, public_key FROM contacts", null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(Contact(c.getString(0), c.getString(1), c.getString(2), false))
            }
        }
        return out
    }
}
