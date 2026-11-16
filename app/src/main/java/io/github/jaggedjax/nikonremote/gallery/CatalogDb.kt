package io.github.jaggedjax.nikonremote.gallery

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import io.github.jaggedjax.nikonremote.ptp.CardItem
import io.github.jaggedjax.nikonremote.ptp.MediaKind

/** One persisted download; [state] is [QUEUE_PENDING] or [QUEUE_FAILED]. */
data class QueueRecord(
    val key: String, val state: String, val attempts: Int, val lastError: String?, val fromBulk: Boolean, val fromCamera: Boolean = false,
)

const val QUEUE_PENDING = "PENDING"
const val QUEUE_FAILED = "FAILED"

/** Metadata cache keyed by (camera serial, filename, size, capture date). Handles are never stored. */
class CatalogDb(context: Context) : SQLiteOpenHelper(context, "catalog.db", null, 4) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE items(
                serial TEXT NOT NULL, filename TEXT NOT NULL, size INTEGER NOT NULL, captured TEXT NOT NULL,
                storage INTEGER NOT NULL, kind TEXT NOT NULL, width INTEGER NOT NULL, height INTEGER NOT NULL,
                PRIMARY KEY(serial, filename, size, captured))""",
        )
        createDownloads(db)
        createQueue(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createDownloads(db)
        if (oldVersion < 3) createQueue(db)
        if (oldVersion in 3..3) db.execSQL("ALTER TABLE queue ADD COLUMN from_camera INTEGER NOT NULL DEFAULT 0")
    }

    private fun createQueue(db: SQLiteDatabase) = db.execSQL(
        """CREATE TABLE IF NOT EXISTS queue(
            serial TEXT NOT NULL, item_key TEXT NOT NULL, state TEXT NOT NULL, attempts INTEGER NOT NULL DEFAULT 0,
            last_error TEXT, from_bulk INTEGER NOT NULL DEFAULT 1, from_camera INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY(serial, item_key))""",
    )

    /** Download queue rows for [serial], oldest first. */
    fun queue(serial: String): List<QueueRecord> = readableDatabase.query(
        "queue", arrayOf("item_key", "state", "attempts", "last_error", "from_bulk", "from_camera"), "serial=?", arrayOf(serial),
        null, null, "rowid",
    ).use { c ->
        buildList {
            while (c.moveToNext()) {
                add(QueueRecord(c.getString(0), c.getString(1), c.getInt(2), c.getString(3), c.getInt(4) != 0, c.getInt(5) != 0))
            }
        }
    }

    /** Inserts or updates a queue row; an existing row keeps its position. */
    fun saveQueued(serial: String, r: QueueRecord) {
        val v = ContentValues().apply {
            put("state", r.state); put("attempts", r.attempts); put("last_error", r.lastError)
            put("from_bulk", if (r.fromBulk) 1 else 0); put("from_camera", if (r.fromCamera) 1 else 0)
        }
        val db = writableDatabase
        if (db.update("queue", v, "serial=? AND item_key=?", arrayOf(serial, r.key)) == 0) {
            v.put("serial", serial); v.put("item_key", r.key)
            db.insert("queue", null, v)
        }
    }

    fun removeQueued(serial: String, key: String) {
        writableDatabase.delete("queue", "serial=? AND item_key=?", arrayOf(serial, key))
    }

    /** Removes the rows in [state] (or all rows when null) for [serial]. */
    fun clearQueue(serial: String, state: String? = null) {
        if (state == null) writableDatabase.delete("queue", "serial=?", arrayOf(serial))
        else writableDatabase.delete("queue", "serial=? AND state=?", arrayOf(serial, state))
    }

    private fun createDownloads(db: SQLiteDatabase) = db.execSQL(
        "CREATE TABLE IF NOT EXISTS downloads(serial TEXT NOT NULL, item_key TEXT NOT NULL, uri TEXT NOT NULL, PRIMARY KEY(serial, item_key))",
    )

    /** item key → saved MediaStore URI for files already downloaded from [serial]. */
    fun downloads(serial: String): Map<String, String> = readableDatabase.query(
        "downloads", arrayOf("item_key", "uri"), "serial=?", arrayOf(serial), null, null, null,
    ).use { c -> buildMap { while (c.moveToNext()) put(c.getString(0), c.getString(1)) } }

    fun markDownloaded(serial: String, key: String, uri: String) {
        val v = ContentValues().apply { put("serial", serial); put("item_key", key); put("uri", uri) }
        writableDatabase.insertWithOnConflict("downloads", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun load(serial: String): List<CardItem> = readableDatabase.query(
        "items", null, "serial=?", arrayOf(serial), null, null, null,
    ).use { c ->
        buildList {
            while (c.moveToNext()) {
                val kind = runCatching { MediaKind.valueOf(c.getString(c.getColumnIndexOrThrow("kind"))) }.getOrNull() ?: continue
                add(
                    CardItem(
                        storageId = c.getLong(c.getColumnIndexOrThrow("storage")),
                        handle = CardItem.NO_HANDLE,
                        filename = c.getString(c.getColumnIndexOrThrow("filename")),
                        size = c.getLong(c.getColumnIndexOrThrow("size")),
                        captureDate = c.getString(c.getColumnIndexOrThrow("captured")),
                        kind = kind,
                        width = c.getLong(c.getColumnIndexOrThrow("width")),
                        height = c.getLong(c.getColumnIndexOrThrow("height")),
                    ),
                )
            }
        }
    }

    fun remove(serial: String, item: CardItem) {
        writableDatabase.delete(
            "items", "serial=? AND filename=? AND size=? AND captured=?",
            arrayOf(serial, item.filename, item.size.toString(), item.captureDate),
        )
    }

    /** Replaces everything cached for [serial] with [items]. */
    fun replace(serial: String, items: List<CardItem>) = write(serial, items, clear = true)

    /** Adds or updates [items] without removing anything, so a partial listing still leaves a cache. */
    fun merge(serial: String, items: List<CardItem>) = write(serial, items, clear = false)

    private fun write(serial: String, items: List<CardItem>, clear: Boolean) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (clear) db.delete("items", "serial=?", arrayOf(serial))
            for (i in items) {
                val v = ContentValues().apply {
                    put("serial", serial); put("filename", i.filename); put("size", i.size)
                    put("captured", i.captureDate); put("storage", i.storageId); put("kind", i.kind.name)
                    put("width", i.width); put("height", i.height)
                }
                db.insertWithOnConflict("items", null, v, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}
