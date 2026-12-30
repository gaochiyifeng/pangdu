package cn.pocket.assistant.pc

import java.io.IOException
import java.security.MessageDigest

internal class TransferMismatchException : IOException("与上次传输不匹配")
internal class TransferResumeUnavailable : IOException("没有可核验的续传位置")

/** Keep room for a provider suffix and avoid cutting a UTF-8 filename or a surrogate pair in half. */
internal fun receivedName(prefix: String, offered: String): String {
    ResumableOffer.validateName(offered)
    val name = prefix + offered
    if (name.toByteArray().size <= 240) return name
    val ext = offered.substringAfterLast('.', "").takeIf { it.length in 1..16 }?.let { ".$it" }.orEmpty()
    var stem = offered.removeSuffix(ext)
    while ((prefix + stem + ext).toByteArray().size > 240) {
        stem = stem.substring(0, stem.offsetByCodePoints(stem.length, -1))
    }
    return prefix + stem.trimEnd('.', ' ') + ext
}

/** Opaque, short-lived hints. No document path, name, permission, credentials or source data. */
internal data class TransferReminder(
    val peer: String, val sending: Boolean, val id: String, val selection: String,
    val total: Long, val position: Long, val updated: Long, val revision: String
) {
    val filename get() = "$peer-${if (sending) "out" else "in"}-$id.resume"

    fun selected(pc: Computer, outgoing: Boolean, uri: String) =
        sending == outgoing && peer == owner(pc) && selection == digest(peer, uri)

    fun checkOffer(pc: Computer, outgoing: Boolean, uri: String, offer: ResumableOffer) {
        if (!selected(pc, outgoing, uri) || total != offer.size || id != key(pc, uri, offer, outgoing))
            throw TransferMismatchException()
    }

    companion object {
        fun owner(pc: Computer): String {
            require(pc.pairedPhone.isNotBlank() && pc.fingerprint.isNotBlank())
            return digest(pc.id, pc.pairedPhone, pc.fingerprint, pc.user, pc.port.toString())
        }

        fun key(pc: Computer, uri: String, offer: ResumableOffer, sending: Boolean): String {
            require(uri.isNotBlank())
            // Keep the original v2 default-port staging key for pre-upgrade receives.
            if (!sending && pc.port == 22) {
                require(pc.pairedPhone.isNotBlank() && pc.fingerprint.isNotBlank())
                return digest(pc.id, pc.pairedPhone, pc.fingerprint, pc.user, uri,
                    offer.name, offer.size.toString(), offer.sha256)
            }
            return digest(owner(pc), if (sending) "out" else "in", uri,
                offer.name, offer.size.toString(), offer.sha256)
        }

        fun digest(vararg fields: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
            for (field in fields) {
                val bytes = field.toByteArray()
                digest.update(bytes.size.toString().toByteArray())
                digest.update(':'.code.toByte())
                digest.update(bytes)
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
