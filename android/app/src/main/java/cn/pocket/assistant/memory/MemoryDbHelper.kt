package cn.pocket.assistant.memory

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.UUID

class MemoryDbHelper(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.executescript("""
            CREATE TABLE IF NOT EXISTS memory_items (
                id TEXT PRIMARY KEY,
                kind TEXT NOT NULL,
                content TEXT NOT NULL,
                grams TEXT NOT NULL,
                event_date TEXT,
                importance INTEGER NOT NULL,
                confidence REAL NOT NULL,
                pinned INTEGER NOT NULL DEFAULT 0,
                status TEXT NOT NULL DEFAULT 'active',
                source_conversation TEXT,
                source_message TEXT,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                last_used_at INTEGER,
                use_count INTEGER NOT NULL DEFAULT 0,
                expires_at INTEGER,
                embedding BLOB
            );
            CREATE VIRTUAL TABLE IF NOT EXISTS memory_fts USING fts4(id, grams);
            CREATE TABLE IF NOT EXISTS daily_digest (
                day TEXT PRIMARY KEY,
                summary TEXT NOT NULL,
                mood TEXT,
                created_at INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS relationship (
                character_id TEXT PRIMARY KEY,
                closeness INTEGER NOT NULL,
                stage TEXT NOT NULL,
                nickname_for_user TEXT,
                last_talk_at INTEGER,
                streak_days INTEGER NOT NULL DEFAULT 0,
                notes TEXT NOT NULL DEFAULT ''
            );
        """)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Version 1 is baseline
    }

    fun insertOrUpdate(item: MemoryItem) {
        writableDatabase.let { db ->
            db.beginTransaction()
            try {
                val values = ContentValues().apply {
                    put("id", item.id)
                    put("kind", item.kind.id)
                    put("content", item.content)
                    put("grams", item.grams)
                    put("event_date", item.eventDate)
                    put("importance", item.importance)
                    put("confidence", item.confidence)
                    put("pinned", if (item.pinned) 1 else 0)
                    put("status", item.status)
                    put("source_conversation", item.sourceConversation)
                    put("source_message", item.sourceMessage)
                    put("created_at", item.createdAt)
                    put("updated_at", item.updatedAt)
                    put("last_used_at", item.lastUsedAt)
                    put("use_count", item.useCount)
                    put("expires_at", item.expiresAt)
                }
                db.insertWithOnConflict("memory_items", null, values, SQLiteDatabase.CONFLICT_REPLACE)

                // Update FTS table
                db.delete("memory_fts", "id = ?", arrayOf(item.id))
                if (item.status == "active") {
                    val ftsValues = ContentValues().apply {
                        put("id", item.id)
                        put("grams", item.grams)
                    }
                    db.insert("memory_fts", null, ftsValues)
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    fun get(id: String): MemoryItem? {
        val cursor = readableDatabase.query("memory_items", null, "id = ?", arrayOf(id), null, null, null)
        return cursor.use {
            if (it.moveToFirst()) cursorToItem(it) else null
        }
    }

    fun delete(id: String) {
        writableDatabase.let { db ->
            db.delete("memory_items", "id = ?", arrayOf(id))
            db.delete("memory_fts", "id = ?", arrayOf(id))
        }
    }

    fun searchCandidates(query: String, limit: Int = 30): List<MemoryItem> {
        val qGrams = toGrams(query)
        val tokens = qGrams.split(" ").filter { it.isNotBlank() }
        if (tokens.isEmpty()) {
            return listActive(limit)
        }

        val ftsQuery = tokens.joinToString(" OR ") { "$it*" }
        val ids = mutableListOf<String>()
        val db = readableDatabase

        runCatching {
            val ftsCursor = db.rawQuery("SELECT id FROM memory_fts WHERE grams MATCH ? LIMIT ?", arrayOf(ftsQuery, limit.toString()))
            ftsCursor.use {
                while (it.moveToNext()) {
                    ids.add(it.getString(0))
                }
            }
        }

        if (ids.isEmpty()) {
            return listActive(limit)
        }

        val placeholders = ids.joinToString(",") { "?" }
        val cursor = db.rawQuery("SELECT * FROM memory_items WHERE id IN ($placeholders) AND status = 'active'", ids.toTypedArray())
        val items = mutableListOf<MemoryItem>()
        cursor.use {
            while (it.moveToNext()) {
                items.add(cursorToItem(it))
            }
        }
        return items
    }

    fun retrieveRelevant(query: String, topK: Int = 8, nowMs: Long = System.currentTimeMillis()): List<MemoryItem> {
        val candidates = searchCandidates(query, limit = 30)
        val qGrams = toGrams(query)
        val scored = candidates.map { item ->
            val score = calculateMemoryScore(qGrams, item, nowMs)
            Pair(item, score)
        }.sortedByDescending { it.second }

        val selected = scored.take(topK).map { it.first }
        // Update lastUsedAt and useCount
        for (item in selected) {
            markUsed(item.id, nowMs)
        }
        return selected
    }

    fun markUsed(id: String, nowMs: Long = System.currentTimeMillis()) {
        writableDatabase.execSQL("UPDATE memory_items SET last_used_at = ?, use_count = use_count + 1 WHERE id = ?", arrayOf<Any>(nowMs, id))
    }

    fun listActive(limit: Int = 100): List<MemoryItem> {
        val cursor = readableDatabase.query("memory_items", null, "status = 'active'", null, null, null, "pinned DESC, importance DESC, updated_at DESC", limit.toString())
        val list = mutableListOf<MemoryItem>()
        cursor.use {
            while (it.moveToNext()) {
                list.add(cursorToItem(it))
            }
        }
        return list
    }

    fun listAll(limit: Int = 500): List<MemoryItem> {
        val cursor = readableDatabase.query("memory_items", null, null, null, null, null, "pinned DESC, importance DESC, updated_at DESC", limit.toString())
        val list = mutableListOf<MemoryItem>()
        cursor.use {
            while (it.moveToNext()) {
                list.add(cursorToItem(it))
            }
        }
        return list
    }

    fun clearAll() {
        writableDatabase.let { db ->
            db.delete("memory_items", null, null)
            db.delete("memory_fts", null, null)
            db.delete("daily_digest", null, null)
        }
    }

    fun exportAllJson(): String {
        val root = org.json.JSONObject()
        root.put("version", 1)
        root.put("exported_at", System.currentTimeMillis())
        val itemsArr = org.json.JSONArray()
        for (item in listAll(1000)) {
            itemsArr.put(org.json.JSONObject().apply {
                put("id", item.id)
                put("kind", item.kind.id)
                put("content", item.content)
                put("event_date", item.eventDate)
                put("importance", item.importance)
                put("confidence", item.confidence.toDouble())
                put("pinned", item.pinned)
                put("status", item.status)
                put("created_at", item.createdAt)
                put("updated_at", item.updatedAt)
            })
        }
        root.put("items", itemsArr)
        val digestsArr = org.json.JSONArray()
        for (d in listRecentDigests(90)) {
            digestsArr.put(org.json.JSONObject().apply {
                put("day", d.day)
                put("summary", d.summary)
                put("mood", d.mood)
                put("created_at", d.createdAt)
            })
        }
        root.put("digests", digestsArr)
        val relsArr = org.json.JSONArray()
        for (cid in listOf("sister", "dog", "pangdu")) {
            val r = getRelationship(cid)
            relsArr.put(org.json.JSONObject().apply {
                put("character_id", r.characterId)
                put("closeness", r.closeness)
                put("stage", r.stage)
                put("nickname_for_user", r.nicknameForUser)
                put("last_talk_at", r.lastTalkAt)
                put("streak_days", r.streakDays)
                put("notes", r.notes)
            })
        }
        root.put("relationships", relsArr)
        return root.toString(2)
    }

    fun importAllJson(jsonStr: String): Int {
        val root = org.json.JSONObject(jsonStr)
        var imported = 0
        val itemsArr = root.optJSONArray("items")
        if (itemsArr != null) {
            for (i in 0 until itemsArr.length()) {
                val o = itemsArr.getJSONObject(i)
                val content = o.optString("content", "").trim()
                if (content.isBlank() || MemoryExtractor.containsSensitiveInfo(content)) continue
                val item = MemoryItem(
                    id = o.optString("id").ifBlank { "mem_" + UUID.randomUUID().toString().replace("-", "").take(16) },
                    kind = MemoryKind.fromId(o.optString("kind", "preference")),
                    content = content,
                    eventDate = o.optString("event_date").takeIf { it.isNotBlank() },
                    importance = o.optInt("importance", 3).coerceIn(1, 5),
                    confidence = o.optDouble("confidence", 1.0).toFloat(),
                    pinned = o.optBoolean("pinned", false),
                    status = o.optString("status", "active"),
                    createdAt = o.optLong("created_at", System.currentTimeMillis()),
                    updatedAt = o.optLong("updated_at", System.currentTimeMillis())
                )
                insertOrUpdate(item)
                imported++
            }
        }
        val digestsArr = root.optJSONArray("digests")
        if (digestsArr != null) {
            for (i in 0 until digestsArr.length()) {
                val o = digestsArr.getJSONObject(i)
                saveDailyDigest(
                    DailyDigest(
                        day = o.getString("day"),
                        summary = o.getString("summary"),
                        mood = o.optString("mood").takeIf { it.isNotBlank() },
                        createdAt = o.optLong("created_at", System.currentTimeMillis())
                    )
                )
            }
        }
        val relsArr = root.optJSONArray("relationships")
        if (relsArr != null) {
            for (i in 0 until relsArr.length()) {
                val o = relsArr.getJSONObject(i)
                saveRelationship(
                    RelationshipState(
                        characterId = o.getString("character_id"),
                        closeness = o.optInt("closeness", 30),
                        stage = o.optString("stage", "初识"),
                        nicknameForUser = o.optString("nickname_for_user").takeIf { it.isNotBlank() } ?: "主人",
                        lastTalkAt = if (o.has("last_talk_at") && !o.isNull("last_talk_at")) o.getLong("last_talk_at") else null,
                        streakDays = o.optInt("streak_days", 0),
                        notes = o.optString("notes", "")
                    )
                )
            }
        }
        return imported
    }

    fun listByKind(kind: MemoryKind, limit: Int = 50): List<MemoryItem> {
        val cursor = readableDatabase.query("memory_items", null, "kind = ? AND status = 'active'", arrayOf(kind.id), null, null, "pinned DESC, importance DESC", limit.toString())
        val list = mutableListOf<MemoryItem>()
        cursor.use {
            while (it.moveToNext()) {
                list.add(cursorToItem(it))
            }
        }
        return list
    }

    fun getRelationship(characterId: String): RelationshipState {
        val cursor = readableDatabase.query("relationship", null, "character_id = ?", arrayOf(characterId), null, null, null)
        return cursor.use {
            if (it.moveToFirst()) {
                RelationshipState(
                    characterId = it.getString(it.getColumnIndexOrThrow("character_id")),
                    closeness = it.getInt(it.getColumnIndexOrThrow("closeness")),
                    stage = it.getString(it.getColumnIndexOrThrow("stage")),
                    nicknameForUser = it.getString(it.getColumnIndexOrThrow("nickname_for_user")),
                    lastTalkAt = if (it.isNull(it.getColumnIndexOrThrow("last_talk_at"))) null else it.getLong(it.getColumnIndexOrThrow("last_talk_at")),
                    streakDays = it.getInt(it.getColumnIndexOrThrow("streak_days")),
                    notes = it.getString(it.getColumnIndexOrThrow("notes"))
                )
            } else {
                val initial = RelationshipState(characterId)
                saveRelationship(initial)
                initial
            }
        }
    }

    fun saveRelationship(rel: RelationshipState) {
        val values = ContentValues().apply {
            put("character_id", rel.characterId)
            put("closeness", rel.closeness.coerceIn(0, 100))
            put("stage", RelationshipState.calculateStage(rel.closeness))
            put("nickname_for_user", rel.nicknameForUser)
            put("last_talk_at", rel.lastTalkAt)
            put("streak_days", rel.streakDays)
            put("notes", rel.notes)
        }
        writableDatabase.insertWithOnConflict("relationship", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun listRecentDigests(limit: Int = 7): List<DailyDigest> {
        val cursor = readableDatabase.query("daily_digest", null, null, null, null, null, "day DESC", limit.toString())
        val list = mutableListOf<DailyDigest>()
        cursor.use {
            while (it.moveToNext()) {
                list.add(DailyDigest(
                    day = it.getString(it.getColumnIndexOrThrow("day")),
                    summary = it.getString(it.getColumnIndexOrThrow("summary")),
                    mood = it.getString(it.getColumnIndexOrThrow("mood")),
                    createdAt = it.getLong(it.getColumnIndexOrThrow("created_at"))
                ))
            }
        }
        return list
    }

    fun saveDailyDigest(digest: DailyDigest) {
        val values = ContentValues().apply {
            put("day", digest.day)
            put("summary", digest.summary)
            put("mood", digest.mood)
            put("created_at", digest.createdAt)
        }
        writableDatabase.insertWithOnConflict("daily_digest", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun migrateFromLegacy(legacyMemories: List<String>) {
        if (legacyMemories.isEmpty()) return
        val existing = listActive(1)
        if (existing.isNotEmpty()) return // Already migrated

        for (text in legacyMemories) {
            val trimmed = text.trim()
            if (trimmed.isNotBlank()) {
                val item = MemoryItem(
                    id = "mem_" + UUID.randomUUID().toString().replace("-", "").take(16),
                    kind = MemoryKind.PREFERENCE,
                    content = trimmed,
                    importance = 4,
                    confidence = 1.0f,
                    pinned = true
                )
                insertOrUpdate(item)
            }
        }
    }

    private fun cursorToItem(c: android.database.Cursor): MemoryItem {
        return MemoryItem(
            id = c.getString(c.getColumnIndexOrThrow("id")),
            kind = MemoryKind.fromId(c.getString(c.getColumnIndexOrThrow("kind"))),
            content = c.getString(c.getColumnIndexOrThrow("content")),
            grams = c.getString(c.getColumnIndexOrThrow("grams")),
            eventDate = if (c.isNull(c.getColumnIndexOrThrow("event_date"))) null else c.getString(c.getColumnIndexOrThrow("event_date")),
            importance = c.getInt(c.getColumnIndexOrThrow("importance")),
            confidence = c.getFloat(c.getColumnIndexOrThrow("confidence")),
            pinned = c.getInt(c.getColumnIndexOrThrow("pinned")) == 1,
            status = c.getString(c.getColumnIndexOrThrow("status")),
            sourceConversation = if (c.isNull(c.getColumnIndexOrThrow("source_conversation"))) null else c.getString(c.getColumnIndexOrThrow("source_conversation")),
            sourceMessage = if (c.isNull(c.getColumnIndexOrThrow("source_message"))) null else c.getString(c.getColumnIndexOrThrow("source_message")),
            createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
            updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at")),
            lastUsedAt = if (c.isNull(c.getColumnIndexOrThrow("last_used_at"))) null else c.getLong(c.getColumnIndexOrThrow("last_used_at")),
            useCount = c.getInt(c.getColumnIndexOrThrow("use_count")),
            expiresAt = if (c.isNull(c.getColumnIndexOrThrow("expires_at"))) null else c.getLong(c.getColumnIndexOrThrow("expires_at"))
        )
    }

    companion object {
        const val DB_NAME = "memory.db"
        const val DB_VERSION = 1

        private fun SQLiteDatabase.executescript(sql: String) {
            val statements = sql.split(";").map { it.trim() }.filter { it.isNotEmpty() }
            for (st in statements) {
                execSQL(st)
            }
        }
    }
}
