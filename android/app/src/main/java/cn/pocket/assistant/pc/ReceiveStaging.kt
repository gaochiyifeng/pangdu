package cn.pocket.assistant.pc

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.UUID

internal class TransferSpaceException(val missing: Long) : IOException("设备空间不足")

/** Application-private staging only. No user-controlled path component, including during cleanup. */
internal class ReceiveStaging(parent: File, private val free: (File) -> Long = { it.usableSpace }) {
    private val root = File(parent, "paired-incoming-v2").absoluteFile.normalize()

    private fun prepare() {
        check(root.isDirectory || root.mkdirs() || root.isDirectory)
        check(!Files.isSymbolicLink(root.toPath()))
    }

    internal fun part(pc: Computer, folder: String, offer: ResumableOffer): File =
        part(TransferReminder.key(pc, folder, offer, false))

    private fun part(id: String) = File(root, "$id.part")
    private fun regular(file: File) = Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun record(pc: Computer, uri: String, offer: ResumableOffer, sending: Boolean): TransferReminder {
        val peer = TransferReminder.owner(pc)
        return TransferReminder(peer, sending, TransferReminder.key(pc, uri, offer, sending),
            TransferReminder.digest(peer, uri), offer.size, 0, 0, UUID.randomUUID().toString())
    }

    // Replace the tiny marker atomically. A killed process leaves either the old or the new marker.
    private fun remember(entry: TransferReminder, position: Long) {
        val dest = File(root, entry.filename)
        val temp = File.createTempFile("checkpoint-", ".tmp", root)
        try {
            temp.writeText("${entry.selection} ${entry.total} $position ${entry.revision}")
            Files.move(temp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    private fun read(file: File): TransferReminder? {
        val (peer, kind, id) = MARKER.matchEntire(file.name)?.destructured ?: return null
        if (!regular(file) || file.length() !in 1..160) return null
        val (selection, size, offset, revision) = BODY.matchEntire(file.readText())?.destructured ?: return null
        val total = size.toLongOrNull()?.takeIf { it in 1..ResumableOffer.MAX } ?: return null
        val sending = kind == "out"
        val data = if (sending) file else part(id)
        if (!regular(data)) return null
        // The receive file is authoritative even after a process death between two writes.
        val position = if (sending) offset.toLongOrNull() ?: return null else data.length()
        if (position !in 1..total) return null
        return TransferReminder(peer, sending, id, selection, total, position, data.lastModified(), revision)
    }

    fun pending(pc: Computer): List<TransferReminder> = synchronized(held) {
        prune()
        val peer = TransferReminder.owner(pc)
        if (!root.isDirectory || Files.isSymbolicLink(root.toPath())) return@synchronized emptyList()
        root.listFiles().orEmpty().mapNotNull { file ->
            if (!file.name.startsWith("$peer-")) return@mapNotNull null
            val id = MARKER.matchEntire(file.name)?.groupValues?.get(3) ?: return@mapNotNull null
            if (part(id).path in held) return@mapNotNull null
            runCatching { read(file) }.getOrNull()
        }.sortedByDescending { it.updated }
    }

    /** Call only after the user confirms this exact snapshot. Never clear another or a newer transfer. */
    fun discard(pc: Computer, entry: TransferReminder): Boolean = synchronized(held) {
        if (!root.isDirectory || Files.isSymbolicLink(root.toPath()) || entry.peer != TransferReminder.owner(pc) ||
            !MARKER.matches(entry.filename) || part(entry.id).path in held) return@synchronized false
        val marker = File(root, entry.filename)
        if (read(marker) != entry) return@synchronized false
        if (!entry.sending && !part(entry.id).delete()) return@synchronized false
        marker.delete()
    }

    private fun acquire(entry: TransferReminder, retry: TransferReminder?) = synchronized(held) {
        prepare()
        prune()
        if (retry != null && read(File(root, entry.filename)) != retry) throw TransferResumeUnavailable()
        check(held.add(part(entry.id).path)) { "当前文件正在传输" }
    }

    /** A send marker is a hint, never proof of how many bytes the remote side retained. */
    fun send(pc: Computer, uri: String, offer: ResumableOffer, wire: ResumableTransfer,
             retry: TransferReminder? = null, open: () -> InputStream) {
        retry?.checkOffer(pc, true, uri, offer)
        val entry = record(pc, uri, offer, true)
        acquire(entry, retry)
        val meter = wire.onPosition
        var recorded = 0L
        var position = 0L
        try {
            wire.onPosition = { bytes ->
                if (bytes == 0L && retry != null) throw TransferResumeUnavailable()
                meter?.invoke(bytes)
                position = bytes
                if (bytes > 0 && (recorded == 0L || bytes - recorded >= CHECKPOINT || bytes == offer.size)) {
                    remember(entry, bytes)
                    recorded = bytes
                }
            }
            wire.send(offer, open)
            File(root, entry.filename).delete()
        } catch (e: Exception) {
            if (position > recorded) runCatching { remember(entry, position) }
            throw e
        } finally {
            wire.onPosition = meter
            synchronized(held) { held.remove(part(entry.id).path) }
        }
    }

    /** A retry must be approved again. A concurrent receive may not truncate this file. */
    fun receive(pc: Computer, folder: String, offer: ResumableOffer, wire: ResumableTransfer,
                retry: TransferReminder? = null, localCopy: Boolean = false, save: (File) -> Unit) {
        retry?.checkOffer(pc, false, folder, offer)
        val entry = record(pc, folder, offer, false)
        val file = part(entry.id)
        acquire(entry, retry)
        var saved = false
        var invalid = false
        try {
            if (!file.createNewFile()) check(regular(file))
            val have = file.length()
            if (have > offer.size) error("本机暂存大小不匹配")
            val duplicate = if (localCopy) offer.size else 0L
            val need = offer.size - have + duplicate + RESERVE - free(root)
            if (need > 0) throw TransferSpaceException(need)
            if (offer.size > 0) remember(entry, 0)
            wire.receive(offer, file) { verified ->
                if (localCopy) {
                    val missing = offer.size + RESERVE - free(root)
                    if (missing > 0) throw TransferSpaceException(missing)
                }
                save(verified)
                saved = true
            }
        } catch (e: TransferIntegrityException) {
            invalid = true
            throw e
        } finally {
            synchronized(held) {
                // A failed receipt must not invite a second save. Never keep corrupt or empty data.
                if (regular(file) && (saved || invalid || file.length() == 0L)) {
                    File(root, entry.filename).delete()
                    file.delete()
                }
                held.remove(file.path)
            }
        }
    }

    fun prune(now: Long = System.currentTimeMillis()) = synchronized(held) {
        if (!root.isDirectory || Files.isSymbolicLink(root.toPath())) return@synchronized
        root.listFiles()?.forEach { file ->
            if (!regular(file) || file.lastModified() !in 1..(now - RETENTION)) return@forEach
            val match = MARKER.matchEntire(file.name)
            when {
                PART.matches(file.name) && file.path !in held -> file.delete()
                match != null -> {
                    val data = part(match.groupValues[3])
                    if (data.path !in held && (match.groupValues[2] == "out" || !regular(data) ||
                            data.lastModified() <= now - RETENTION)) file.delete()
                }
                TEMP.matches(file.name) -> file.delete()
            }
        }
    }

    companion object {
        private val held = mutableSetOf<String>()
        private val PART = Regex("[a-f0-9]{64}[.]part")
        private val MARKER = Regex("([a-f0-9]{64})-(in|out)-([a-f0-9]{64})[.]resume")
        private val BODY = Regex("([a-f0-9]{64}) ([0-9]{1,10}) ([0-9]{1,10}) ([a-f0-9-]{36})")
        private val TEMP = Regex("checkpoint-[0-9]+[.]tmp")
        private const val CHECKPOINT = 4L * 1024 * 1024
        const val RESERVE = 16L * 1024 * 1024
        const val RETENTION = 24L * 60 * 60 * 1000
    }
}
