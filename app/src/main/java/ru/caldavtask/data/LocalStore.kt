package ru.caldavtask.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import ru.caldavtask.protocol.DavResource
import ru.caldavtask.protocol.DavResponse
import ru.caldavtask.protocol.DavProperty

data class Pending(val id: Long, val collection: String, val href: String, val kind: String, val etag: String?, val body: String?, val baseBody: String?, val writeAccepted: Boolean)
data class SyncConflict(val operation: Pending, val remote: DavResource?)
data class LocalReminderResource(val account: String, val href: String, val body: String, val localMinutes: Int?)
data class PendingMove(val id: Long, val sourceCollection: String, val sourceHref: String, val sourceEtag: String, val sourceBody: String, val targetCollection: String, val targetHref: String, val sourceName: String, val targetName: String, val yandex: Boolean, val state: String)
internal object QueueLock

/** Resources and their pending operations are committed together. */
class LocalStore(context: Context) : SQLiteOpenHelper(context, "calendar.db", null, 6) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE resources (account TEXT NOT NULL, collection TEXT NOT NULL, href TEXT NOT NULL, etag TEXT, body TEXT NOT NULL, deleted INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(account, href))")
        db.execSQL("CREATE TABLE operations (id INTEGER PRIMARY KEY AUTOINCREMENT, account TEXT NOT NULL, collection TEXT NOT NULL, href TEXT NOT NULL, kind TEXT NOT NULL, etag TEXT, body TEXT, base_body TEXT, write_accepted INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE TABLE collections (account TEXT NOT NULL, href TEXT NOT NULL, title TEXT NOT NULL, components TEXT NOT NULL, PRIMARY KEY(account,href))")
        db.execSQL("CREATE TABLE conflicts (operation_id INTEGER PRIMARY KEY, remote_etag TEXT, remote_body TEXT)")
        db.execSQL("CREATE TABLE local_reminders (account TEXT NOT NULL, href TEXT NOT NULL, minutes_before INTEGER NOT NULL, PRIMARY KEY(account,href))")
        createMoves(db)
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion == 1) db.execSQL("CREATE TABLE collections (account TEXT NOT NULL, href TEXT NOT NULL, title TEXT NOT NULL, components TEXT NOT NULL, PRIMARY KEY(account,href))")
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE operations ADD COLUMN base_body TEXT")
            db.execSQL("CREATE TABLE conflicts (operation_id INTEGER PRIMARY KEY, remote_etag TEXT, remote_body TEXT)")
        }
        if (oldVersion < 4) db.execSQL("ALTER TABLE operations ADD COLUMN write_accepted INTEGER NOT NULL DEFAULT 0")
        if (oldVersion < 5) db.execSQL("CREATE TABLE local_reminders (account TEXT NOT NULL, href TEXT NOT NULL, minutes_before INTEGER NOT NULL, PRIMARY KEY(account,href))")
        if (oldVersion < 6) createMoves(db)
    }
    private fun createMoves(db: SQLiteDatabase) = db.execSQL("CREATE TABLE moves (id INTEGER PRIMARY KEY AUTOINCREMENT, account TEXT NOT NULL, source_collection TEXT NOT NULL, source_href TEXT NOT NULL, source_etag TEXT NOT NULL, source_body TEXT NOT NULL, target_collection TEXT NOT NULL, target_href TEXT NOT NULL, source_name TEXT NOT NULL, target_name TEXT NOT NULL, yandex INTEGER NOT NULL, state TEXT NOT NULL)")

    fun saveCollections(account: String, collections: List<DavResponse>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("collections", "account=?", arrayOf(account))
            for (c in collections) {
                val values = ContentValues().apply { put("account", account); put("href", c.href); put("title", c.properties[DavProperty("DAV:", "displayname")].orEmpty()); put("components", c.components.joinToString(",")) }
                db.insertOrThrow("collections", null, values)
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    fun collections(account: String): List<DavResponse> {
        val result = mutableListOf<DavResponse>()
        readableDatabase.rawQuery("SELECT href,title,components FROM collections WHERE account=?", arrayOf(account)).use { c ->
            while (c.moveToNext()) result.add(DavResponse(c.getString(0), mapOf(DavProperty("DAV:", "displayname") to c.getString(1)), c.getString(2).split(',').filter { it.isNotEmpty() }.toSet()))
        }
        return result
    }

    fun list(account: String, collection: String): List<DavResource> {
        val result = mutableListOf<DavResource>()
        readableDatabase.rawQuery("SELECT href,etag,body FROM resources WHERE account=? AND collection=? AND deleted=0", arrayOf(account, collection)).use { c ->
            while (c.moveToNext()) result.add(DavResource(c.getString(0), if (c.isNull(1)) null else c.getString(1), c.getString(2)))
        }
        return result
    }
    fun reminderResources(): List<LocalReminderResource> {
        val result = mutableListOf<LocalReminderResource>()
        readableDatabase.rawQuery("SELECT r.account,r.href,r.body,l.minutes_before FROM resources r JOIN collections c ON c.account=r.account AND c.href=r.collection LEFT JOIN local_reminders l ON l.account=r.account AND l.href=r.href WHERE r.deleted=0", null).use { c ->
            while (c.moveToNext()) result.add(LocalReminderResource(c.getString(0), c.getString(1), c.getString(2), if (c.isNull(3)) null else c.getInt(3)))
        }
        return result
    }
    fun resource(account: String, href: String): Pair<String, DavResource>? {
        return readableDatabase.rawQuery("SELECT collection,etag,body FROM resources WHERE account=? AND href=? AND deleted=0", arrayOf(account, href)).use { c ->
            if (!c.moveToFirst()) null else c.getString(0) to DavResource(href, if (c.isNull(1)) null else c.getString(1), c.getString(2))
        }
    }

    fun replaceRemote(account: String, collection: String, resources: List<DavResource>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL("DELETE FROM resources WHERE account=? AND collection=? AND href NOT IN (SELECT href FROM operations WHERE account=?)", arrayOf(account, collection, account))
            for (item in resources) {
                val pending = db.rawQuery("SELECT 1 FROM operations WHERE account=? AND href=? LIMIT 1", arrayOf(account, item.href)).use { it.moveToFirst() }
                if (!pending) putResource(db, account, collection, item, false)
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun enqueue(account: String, collection: String, resource: DavResource, kind: String, localReminderMinutes: Int? = null) = synchronized(QueueLock) {
        require(kind in setOf("CREATE", "UPDATE", "DELETE"))
        val db = writableDatabase
        db.beginTransaction()
        try {
            val moving = db.rawQuery("SELECT 1 FROM moves WHERE account=? AND (source_href=? OR target_href=?) LIMIT 1", arrayOf(account, resource.href, resource.href)).use { it.moveToFirst() }
            require(!moving) { "This item is being moved" }
            val existing = db.rawQuery("SELECT id,kind,etag,write_accepted FROM operations WHERE account=? AND href=? LIMIT 1", arrayOf(account, resource.href)).use { c ->
                if (c.moveToFirst()) { require(c.getInt(3) == 0) { "Waiting for server to confirm previous write" }; Triple(c.getLong(0), c.getString(1), if (c.isNull(2)) null else c.getString(2)) } else null
            }
            if (existing?.second == "CREATE" && kind == "DELETE") {
                db.delete("operations", "id=?", arrayOf(existing.first.toString()))
                db.delete("resources", "account=? AND href=?", arrayOf(account, resource.href))
                db.delete("local_reminders", "account=? AND href=?", arrayOf(account, resource.href))
            } else {
                require(existing?.second != "DELETE") { "This item is pending deletion" }
                val effectiveKind = if (existing?.second == "CREATE") "CREATE" else kind
                val baseEtag = if (existing == null) resource.etag else existing.third
                val original = if (existing == null && kind != "CREATE") db.rawQuery("SELECT body FROM resources WHERE account=? AND href=?", arrayOf(account, resource.href)).use { if (it.moveToFirst()) it.getString(0) else null } else null
                putResource(db, account, collection, resource.copy(etag = baseEtag), kind == "DELETE")
                val values = ContentValues().apply { put("account", account); put("collection", collection); put("href", resource.href); put("kind", effectiveKind); put("etag", baseEtag); put("body", resource.body) }
                if (existing == null && kind != "CREATE") values.put("base_body", original)
                if (existing == null) db.insertOrThrow("operations", null, values)
                else db.update("operations", values, "id=?", arrayOf(existing.first.toString()))
                if (localReminderMinutes != null) {
                    require(kind == "CREATE" && localReminderMinutes in 0..10080)
                    val reminder = ContentValues().apply { put("account", account); put("href", resource.href); put("minutes_before", localReminderMinutes) }
                    db.insertOrThrow("local_reminders", null, reminder)
                }
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun pending(account: String): List<Pending> {
        val result = mutableListOf<Pending>()
        readableDatabase.rawQuery("SELECT id,collection,href,kind,etag,body,base_body,write_accepted FROM operations WHERE account=? AND id NOT IN (SELECT operation_id FROM conflicts) ORDER BY id", arrayOf(account)).use { c ->
            while (c.moveToNext()) result.add(Pending(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), if (c.isNull(4)) null else c.getString(4), if (c.isNull(5)) null else c.getString(5), if (c.isNull(6)) null else c.getString(6), c.getInt(7) != 0))
        }
        return result
    }
    fun hasPendingInCollection(account: String, collection: String): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM operations WHERE account=? AND collection=? UNION ALL SELECT 1 FROM moves WHERE account=? AND (source_collection=? OR target_collection=?) LIMIT 1", arrayOf(account, collection, account, collection, collection)).use { it.moveToFirst() }

    fun enqueueMove(account: String, sourceCollection: String, source: DavResource, targetCollection: String, targetHref: String, sourceName: String, targetName: String, yandex: Boolean) = synchronized(QueueLock) {
        require(sourceCollection != targetCollection && source.etag != null)
        val db = writableDatabase
        db.beginTransaction()
        try {
            val occupied = db.rawQuery("SELECT 1 FROM operations WHERE account=? AND href=? UNION ALL SELECT 1 FROM moves WHERE account=? AND (source_href=? OR target_href=?) LIMIT 1", arrayOf(account, source.href, account, source.href, targetHref)).use { it.moveToFirst() }
            require(!occupied) { "Item has unsynchronized changes or is already being moved" }
            val stored = db.rawQuery("SELECT etag,body FROM resources WHERE account=? AND collection=? AND href=? AND deleted=0", arrayOf(account, sourceCollection, source.href)).use { c -> c.moveToFirst() && c.getString(0) == source.etag && c.getString(1) == source.body }
            require(stored) { "Local item changed; reload before moving" }
            val values = ContentValues().apply {
                put("account", account); put("source_collection", sourceCollection); put("source_href", source.href); put("source_etag", source.etag); put("source_body", source.body)
                put("target_collection", targetCollection); put("target_href", targetHref); put("source_name", sourceName); put("target_name", targetName); put("yandex", if (yandex) 1 else 0); put("state", "COPY")
            }
            db.insertOrThrow("moves", null, values)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    fun moves(account: String): List<PendingMove> {
        val result = mutableListOf<PendingMove>()
        readableDatabase.rawQuery("SELECT id,source_collection,source_href,source_etag,source_body,target_collection,target_href,source_name,target_name,yandex,state FROM moves WHERE account=? ORDER BY id", arrayOf(account)).use { c ->
            while (c.moveToNext()) result.add(PendingMove(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5), c.getString(6), c.getString(7), c.getString(8), c.getInt(9) != 0, c.getString(10)))
        }
        return result
    }
    fun moveState(account: String, id: Long, state: String) {
        require(state in setOf("COPY", "VERIFY", "DELETE", "ATTENTION", "ATTENTION_VERIFY", "ATTENTION_SOURCE"))
        check(writableDatabase.update("moves", ContentValues().apply { put("state", state) }, "account=? AND id=?", arrayOf(account, id.toString())) == 1)
    }
    fun finishMove(account: String, move: PendingMove, target: DavResource) {
        val db = writableDatabase; db.beginTransaction()
        try {
            db.delete("resources", "account=? AND href=?", arrayOf(account, move.sourceHref))
            putResource(db, account, move.targetCollection, target, false)
            db.execSQL("UPDATE local_reminders SET href=? WHERE account=? AND href=?", arrayOf(move.targetHref, account, move.sourceHref))
            check(db.delete("moves", "account=? AND id=?", arrayOf(account, move.id.toString())) == 1)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    fun stopMove(account: String, id: Long) = synchronized(QueueLock) {
        writableDatabase.delete("moves", "account=? AND id=?", arrayOf(account, id.toString()))
    }

    fun recordConflict(operation: Pending, remote: DavResource?) {
        val values = ContentValues().apply { put("operation_id", operation.id); put("remote_etag", remote?.etag); put("remote_body", remote?.body) }
        writableDatabase.insertWithOnConflict("conflicts", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }
    fun conflicts(account: String): List<SyncConflict> {
        val result = mutableListOf<SyncConflict>()
        readableDatabase.rawQuery("SELECT o.id,o.collection,o.href,o.kind,o.etag,o.body,o.base_body,c.remote_etag,c.remote_body,o.write_accepted FROM operations o JOIN conflicts c ON c.operation_id=o.id WHERE o.account=? ORDER BY o.id", arrayOf(account)).use { c ->
            fun value(index: Int) = if (c.isNull(index)) null else c.getString(index)
            while (c.moveToNext()) {
                val op = Pending(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), value(4), value(5), value(6), c.getInt(9) != 0)
                result.add(SyncConflict(op, value(8)?.let { DavResource(op.href, value(7), it) }))
            }
        }
        return result
    }
    fun markWriteAccepted(account: String, op: Pending) {
        val values = ContentValues().apply { put("write_accepted", 1) }
        check(writableDatabase.update("operations", values, "id=? AND account=?", arrayOf(op.id.toString(), account)) == 1)
    }
    fun resolve(account: String, conflict: SyncConflict, keepLocal: Boolean) = synchronized(QueueLock) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val op = conflict.operation
            if (keepLocal) {
                require(op.kind != "CREATE" && conflict.remote?.etag != null) { "Cannot overwrite a deleted or unversioned resource" }
                val remote = requireNotNull(conflict.remote)
                val values = ContentValues().apply { put("etag", remote.etag); put("base_body", remote.body) }
                check(db.update("operations", values, "id=? AND account=?", arrayOf(op.id.toString(), account)) == 1)
            } else {
                if (conflict.remote == null) {
                    db.delete("resources", "account=? AND href=?", arrayOf(account, op.href))
                    db.delete("local_reminders", "account=? AND href=?", arrayOf(account, op.href))
                }
                else putResource(db, account, op.collection, conflict.remote, false)
                check(db.delete("operations", "id=? AND account=?", arrayOf(op.id.toString(), account)) == 1)
            }
            db.delete("conflicts", "operation_id=?", arrayOf(op.id.toString()))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun acknowledge(account: String, operation: Pending, resource: DavResource?) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (resource == null) {
                db.execSQL("DELETE FROM resources WHERE account=? AND href=?", arrayOf(account, operation.href))
                db.delete("local_reminders", "account=? AND href=?", arrayOf(account, operation.href))
            }
            else putResource(db, account, operation.collection, resource, false)
            db.delete("operations", "id=? AND account=?", arrayOf(operation.id.toString(), account))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    private fun putResource(db: SQLiteDatabase, account: String, collection: String, resource: DavResource, deleted: Boolean) {
        val v = ContentValues().apply { put("account", account); put("collection", collection); put("href", resource.href); put("etag", resource.etag); put("body", resource.body); put("deleted", if (deleted) 1 else 0) }
        db.insertWithOnConflict("resources", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }
}
