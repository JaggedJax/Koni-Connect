package io.github.jaggedjax.nikonremote.gallery

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import io.github.jaggedjax.nikonremote.ptp.CardItem
import io.github.jaggedjax.nikonremote.ptp.MediaKind

/** Metadata cache keyed by (camera serial, filename, size, capture date). Handles are never stored. */
class CatalogDb(context: Context) : SQLiteOpenHelper(context, "catalog.db", null, 2) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE items(
                serial TEXT NOT NULL, filename TEXT NOT NULL, size INTEGER NOT NULL, captured TEXT NOT NULL,
                storage INTEGER NOT NULL, kind TEXT NOT NULL, width INTEGER NOT NULL, height INTEGER NOT NULL,
                PRIMARY KEY(serial, filename, size, captured))""",
        )
        createDownloads(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createDownloads(db)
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
