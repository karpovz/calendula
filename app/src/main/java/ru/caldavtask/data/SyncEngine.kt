package ru.caldavtask.data

import ru.caldavtask.protocol.CalDavClient
import ru.caldavtask.protocol.DavException
import ru.caldavtask.protocol.DavProperty
import ru.caldavtask.protocol.DavResource
import ru.caldavtask.protocol.ThreeWayMerge
import ru.caldavtask.protocol.MoveVerification
import ru.caldavtask.protocol.ICalendarWriter

class SyncEngine(private val store: LocalStore, private val client: CalDavClient, private val account: String) {
    private fun readAccepted(op: Pending): DavResource = try { client.get(op.href) } catch (e: DavException) {
        if (e.code == 404) throw java.io.IOException("Server has not yet made the accepted resource available", e)
        throw e
    }
    fun refresh(collection: String): List<DavResource> = synchronized(QueueLock) {
        flush()
        val resources = client.list(collection).filter { !client.sameCollection(it.href, collection) }.map { response ->
            val resource = client.get(response.href)
            resource.copy(etag = resource.etag ?: response.properties[DavProperty("DAV:", "getetag")])
        }
        store.replaceRemote(account, collection, resources)
        store.list(account, collection)
    }
    /** Stops at the first failure. No failed operation or local version is discarded. */
    fun flush() = synchronized(QueueLock) {
        for (op in store.pending(account)) {
            if (op.writeAccepted) {
                store.acknowledge(account, op, readAccepted(op))
                continue
            }
            try {
            when (op.kind) {
                "CREATE" -> {
                    try { client.create(op.href, requireNotNull(op.body)) }
                    catch (e: DavException) {
                        if (e.code != 412 || client.get(op.href).body != op.body) throw e
                    }
                    store.markWriteAccepted(account, op)
                    store.acknowledge(account, op, readAccepted(op))
                }
                "UPDATE" -> {
                    try { client.update(op.href, requireNotNull(op.etag), requireNotNull(op.body)) }
                    catch (e: DavException) {
                        if (e.code != 412) throw e
                        val remote = client.get(op.href)
                        if (remote.body != op.body) {
                            val merged = op.baseBody?.let { ThreeWayMerge.merge(it, requireNotNull(op.body), remote.body) }
                            if (merged == null || remote.etag == null) throw e
                            client.update(op.href, remote.etag, merged)
                        }
                    }
                    store.markWriteAccepted(account, op)
                    store.acknowledge(account, op, readAccepted(op))
                }
                "DELETE" -> {
                    client.delete(op.href, requireNotNull(op.etag))
                    store.acknowledge(account, op, null)
                }
                else -> error("Unknown operation")
            }
            } catch (e: DavException) {
                if (e.code != 412 && e.code != 404) throw e
                val remote = try { client.get(op.href) } catch (fetch: DavException) {
                    if (fetch.code == 404) null else throw fetch
                }
                store.recordConflict(op, remote)
            }
        }
        flushMoves()
    }
    private fun flushMoves() {
        for (move in store.moves(account)) {
            if (move.state.startsWith("ATTENTION")) continue
            if (!ICalendarWriter.canDeleteWithoutScheduling(move.sourceBody, move.yandex)) { store.moveState(account, move.id, "ATTENTION_VERIFY"); continue }
            var state = move.state
            if (state == "COPY") {
                try { client.create(move.targetHref, move.sourceBody) }
                catch (e: DavException) {
                    if (e.code != 412) throw e
                    val existing = try { client.get(move.targetHref) } catch (fetch: DavException) {
                        if (fetch.code == 404) throw java.io.IOException("Copy not yet readable", fetch) else throw fetch
                    }
                    if (!MoveVerification.preserves(move.sourceBody, existing.body, move.sourceName, move.targetName, move.yandex)) {
                        store.moveState(account, move.id, "ATTENTION_VERIFY"); continue
                    }
                }
                store.moveState(account, move.id, "VERIFY"); state = "VERIFY"
            }
            if (state == "VERIFY" || state == "DELETE") {
                val target = try { client.get(move.targetHref) } catch (e: DavException) {
                    if (e.code == 404) throw java.io.IOException("Copy not yet readable", e) else throw e
                }
                if (!MoveVerification.preserves(move.sourceBody, target.body, move.sourceName, move.targetName, move.yandex) || target.etag == null) {
                    store.moveState(account, move.id, "ATTENTION_VERIFY"); continue
                }
                if (state == "VERIFY") store.moveState(account, move.id, "DELETE")
                try { client.delete(move.sourceHref, move.sourceEtag) } catch (e: DavException) {
                    if (e.code == 404 || e.code == 412) { store.moveState(account, move.id, "ATTENTION_SOURCE"); continue }
                    throw e
                }
                store.finishMove(account, move, target)
            }
        }
    }
}
