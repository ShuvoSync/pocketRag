package com.pocketrag.retrieval

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.pocketrag.data.DocRef
import com.pocketrag.parser.ParsedChunk

/**
 * Persistent local index: an FTS5 table with the document chunks plus a small
 * registry of documents so the app can restore the last session instantly.
 */
class FtsIndex(context: Context) : SQLiteOpenHelper(context, "pocketrag.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        createSchema(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS chunks")
        db.execSQL("DROP TABLE IF EXISTS docs")
        createSchema(db)
    }

    private fun createSchema(db: SQLiteDatabase) {
        db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS chunks USING fts5(doc_name, source, text)")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS docs(" +
                "doc_name TEXT PRIMARY KEY, " +
                "uri TEXT, " +
                "chunk_count INTEGER NOT NULL DEFAULT 0, " +
                "added_at INTEGER NOT NULL DEFAULT 0)"
        )
    }

    /** Replaces any previous chunks for this document, so re-uploading does not duplicate. */
    fun replaceChunks(docName: String, chunks: List<ParsedChunk>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("chunks", "doc_name = ?", arrayOf(docName))
            for (chunk in chunks) {
                val values = ContentValues().apply {
                    put("doc_name", docName)
                    put("source", chunk.source)
                    put("text", chunk.text)
                }
                db.insert("chunks", null, values)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun registerDocument(docName: String, uri: String?, chunkCount: Int) {
        val values = ContentValues().apply {
            put("doc_name", docName)
            put("uri", uri)
            put("chunk_count", chunkCount)
            put("added_at", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("docs", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun updateChunkCount(docName: String, chunkCount: Int) {
        val values = ContentValues().apply { put("chunk_count", chunkCount) }
        writableDatabase.update("docs", values, "doc_name = ?", arrayOf(docName))
    }

    fun documents(): List<DocRef> {
        val out = mutableListOf<DocRef>()
        readableDatabase.rawQuery(
            "SELECT doc_name, uri, chunk_count, added_at FROM docs ORDER BY added_at DESC",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                out += DocRef(
                    name = cursor.getString(0),
                    uri = cursor.getString(1),
                    chunkCount = cursor.getInt(2),
                    addedAt = cursor.getLong(3)
                )
            }
        }
        return out
    }

    /** Returns all cached chunks of one document in their original order (for editing). */
    fun chunksForDocument(docName: String): List<ParsedChunk> {
        val out = mutableListOf<ParsedChunk>()
        readableDatabase.rawQuery(
            "SELECT doc_name, source, text FROM chunks WHERE doc_name = ? ORDER BY rowid",
            arrayOf(docName)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                out += ParsedChunk(
                    docName = cursor.getString(0),
                    source = cursor.getString(1),
                    text = cursor.getString(2)
                )
            }
        }
        return out
    }

    fun hasDocument(docName: String): Boolean {
        readableDatabase.rawQuery(
            "SELECT 1 FROM chunks WHERE doc_name = ? LIMIT 1",
            arrayOf(docName)
        ).use { cursor ->
            return cursor.moveToFirst()
        }
    }

    fun deleteDocument(docName: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("chunks", "doc_name = ?", arrayOf(docName))
            db.delete("docs", "doc_name = ?", arrayOf(docName))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun clearAll() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("chunks", null, null)
            db.delete("docs", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Full-text search. When [docNames] is non-null, results are restricted to
     * those documents (per-chat document scope).
     */
    fun search(query: String, limit: Int = 4, docNames: List<String>? = null): List<ParsedChunk> {
        // Keep Unicode letters/digits (CJK, accented words, Cyrillic, etc.).
        val terms = query.split(Regex("[^\\p{L}\\p{N}_]+"))
            .filter { it.length >= 2 }
            .distinct()
        if (terms.isEmpty()) return emptyList()
        val scope = docNames?.map { it.trim() }?.filter { it.isNotEmpty() }
        if (scope != null && scope.isEmpty()) return emptyList()

        // Match only the chunk text column (not doc_name/source labels like
        // "Page"/"Rows"). Non-ASCII runs use prefix matching because unicode61
        // keeps whole CJK runs as one token.
        val ftsQuery = terms.joinToString(" OR ") { term ->
            val prefix = if (term.any { it > '\u007F' }) "*" else ""
            "text : \"$term\"$prefix"
        }
        val scopeClause = if (scope != null) {
            " AND doc_name IN (${scope.joinToString(",") { "?" }})"
        } else {
            ""
        }
        val args = buildList {
            add(ftsQuery)
            scope?.forEach { add(it) }
            add(limit.toString())
        }.toTypedArray()

        val results = mutableListOf<ParsedChunk>()
        readableDatabase.rawQuery(
            "SELECT doc_name, source, text FROM chunks WHERE chunks MATCH ?$scopeClause ORDER BY rank LIMIT ?",
            args
        ).use { cursor ->
            while (cursor.moveToNext()) {
                results += ParsedChunk(
                    docName = cursor.getString(0),
                    source = cursor.getString(1),
                    text = cursor.getString(2)
                )
            }
        }
        return results
    }
}
