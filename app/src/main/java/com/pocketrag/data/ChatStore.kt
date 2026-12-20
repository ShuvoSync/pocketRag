package com.pocketrag.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Persists chat sessions (each scoped to a subset of cached documents) and
 * their messages, so you can switch between chats across restarts.
 */
class ChatStore(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "pocketrag_chats.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS chats(" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "title TEXT NOT NULL, " +
                "doc_names TEXT NOT NULL, " +
                "created_at INTEGER NOT NULL, " +
                "updated_at INTEGER NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS messages(" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "chat_id INTEGER NOT NULL, " +
                "role TEXT NOT NULL, " +
                "text TEXT NOT NULL, " +
                "sources TEXT NOT NULL, " +
                "created_at INTEGER NOT NULL)"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_messages_chat ON messages(chat_id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS messages")
        db.execSQL("DROP TABLE IF EXISTS chats")
        onCreate(db)
    }

    fun listChats(): List<ChatSession> {
        val out = mutableListOf<ChatSession>()
        readableDatabase.rawQuery(
            "SELECT c.id, c.title, c.doc_names, c.updated_at, " +
                "(SELECT COUNT(*) FROM messages m WHERE m.chat_id = c.id) " +
                "FROM chats c ORDER BY c.updated_at DESC, c.id DESC",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                out += ChatSession(
                    id = cursor.getLong(0),
                    title = cursor.getString(1),
                    docNames = splitList(cursor.getString(2)),
                    updatedAt = cursor.getLong(3),
                    messageCount = cursor.getInt(4)
                )
            }
        }
        return out
    }

    fun createChat(docNames: List<String>): Long {
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put("title", "New chat")
            put("doc_names", joinList(docNames))
            put("created_at", now)
            put("updated_at", now)
        }
        return writableDatabase.insert("chats", null, values)
    }

    fun updateChatDocuments(chatId: Long, docNames: List<String>) {
        val values = ContentValues().apply {
            put("doc_names", joinList(docNames))
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.update("chats", values, "id = ?", arrayOf(chatId.toString()))
    }

    /**
     * Removes [docName] from every chat's document scope (keeping message
     * history and the chat's updated_at ordering intact).
     */
    fun removeDocumentFromAllChats(docName: String) = updateScopes { it != docName }

    /**
     * Drops document names that are not in [available] from every chat scope,
     * without touching updated_at so cleanup never reorders the chat list.
     */
    fun pruneMissingDocuments(available: Set<String>) = updateScopes { it in available }

    private fun updateScopes(keep: (String) -> Boolean) {
        val updates = mutableListOf<Pair<Long, List<String>>>()
        readableDatabase.rawQuery("SELECT id, doc_names FROM chats", null).use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                val docs = splitList(cursor.getString(1))
                val filtered = docs.filter(keep)
                if (filtered != docs) updates += id to filtered
            }
        }
        if (updates.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for ((id, docs) in updates) {
                val values = ContentValues().apply { put("doc_names", joinList(docs)) }
                db.update("chats", values, "id = ?", arrayOf(id.toString()))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun setTitle(chatId: Long, title: String) {
        val values = ContentValues().apply { put("title", title) }
        writableDatabase.update("chats", values, "id = ?", arrayOf(chatId.toString()))
    }

    fun deleteChat(chatId: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("messages", "chat_id = ?", arrayOf(chatId.toString()))
            db.delete("chats", "id = ?", arrayOf(chatId.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun messages(chatId: Long): List<ChatMessage> {
        val out = mutableListOf<ChatMessage>()
        readableDatabase.rawQuery(
            "SELECT role, text, sources FROM messages WHERE chat_id = ? ORDER BY id ASC",
            arrayOf(chatId.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val role = if (cursor.getString(0) == ChatRole.USER.name) ChatRole.USER else ChatRole.ASSISTANT
                out += ChatMessage(
                    role = role,
                    text = cursor.getString(1),
                    sources = splitList(cursor.getString(2))
                )
            }
        }
        return out
    }

    fun addMessage(chatId: Long, message: ChatMessage) {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put("chat_id", chatId)
                put("role", message.role.name)
                put("text", message.text)
                put("sources", joinList(message.sources))
                put("created_at", now)
            }
            db.insert("messages", null, values)
            db.update(
                "chats",
                ContentValues().apply { put("updated_at", now) },
                "id = ?",
                arrayOf(chatId.toString())
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun joinList(items: List<String>): String =
        items.filter { it.isNotBlank() }.joinToString(SEPARATOR)

    private fun splitList(value: String?): List<String> =
        value?.split(SEPARATOR)?.filter { it.isNotBlank() } ?: emptyList()

    private companion object {
        const val SEPARATOR = "\u001F"
    }
}
