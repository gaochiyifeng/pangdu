package cn.pocket.assistant.ledger

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * T09-04: local-only ledger. Android's own SQLiteOpenHelper, no new dependency.
 * `raw_hash` has a UNIQUE index so a notification delivered twice is booked once.
 */
class LedgerDb(context: Context) : SQLiteOpenHelper(context, "ledger.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE ledger(
                 id INTEGER PRIMARY KEY AUTOINCREMENT,
                 time INTEGER NOT NULL,
                 amount_cents INTEGER NOT NULL,
                 merchant TEXT NOT NULL,
                 category TEXT NOT NULL,
                 source TEXT NOT NULL,
                 direction TEXT NOT NULL,
                 raw_hash TEXT NOT NULL UNIQUE)"""
        )
        db.execSQL("CREATE INDEX ledger_time ON ledger(time)")
        db.execSQL("CREATE TABLE merchant_category(merchant TEXT PRIMARY KEY, category TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    /** Returns true when a new row was written, false for a duplicate notification. */
    @Synchronized
    fun insertIfNew(entry: LedgerEntry, learned: Map<String, String> = learnedMap()): Boolean {
        val category = learned[entry.merchant] ?: entry.category
        val values = ContentValues().apply {
            put("time", entry.time)
            put("amount_cents", entry.amountCents)
            put("merchant", entry.merchant)
            put("category", category)
            put("source", entry.source)
            put("direction", entry.direction.name)
            put("raw_hash", entry.rawHash)
        }
        return writableDatabase.insertWithOnConflict("ledger", null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1L
    }

    @Synchronized
    fun since(start: Long): List<LedgerRecord> {
        val result = mutableListOf<LedgerRecord>()
        readableDatabase.rawQuery(
            "SELECT id, time, amount_cents, merchant, category, source, direction FROM ledger WHERE time >= ? ORDER BY time DESC",
            arrayOf(start.toString())
        ).use { c ->
            while (c.moveToNext()) {
                result.add(
                    LedgerRecord(
                        id = c.getLong(0), time = c.getLong(1), amountCents = c.getLong(2),
                        merchant = c.getString(3), category = c.getString(4), source = c.getString(5),
                        direction = runCatching { LedgerDirection.valueOf(c.getString(6)) }.getOrDefault(LedgerDirection.PAY)
                    )
                )
            }
        }
        return result
    }

    @Synchronized
    fun learnedMap(): Map<String, String> {
        val map = mutableMapOf<String, String>()
        readableDatabase.rawQuery("SELECT merchant, category FROM merchant_category", null).use { c ->
            while (c.moveToNext()) map[c.getString(0)] = c.getString(1)
        }
        return map
    }

    /** The user corrected a category: remember the merchant and update its existing rows. */
    @Synchronized
    fun setCategory(merchant: String, category: String) {
        writableDatabase.insertWithOnConflict(
            "merchant_category", null,
            ContentValues().apply { put("merchant", merchant); put("category", category) },
            SQLiteDatabase.CONFLICT_REPLACE
        )
        writableDatabase.update("ledger", ContentValues().apply { put("category", category) }, "merchant = ?", arrayOf(merchant))
    }

    @Synchronized
    fun clear() {
        writableDatabase.delete("ledger", null, null)
    }
}
