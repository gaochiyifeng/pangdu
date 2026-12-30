package cn.pocket.assistant.pc

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** A single foreground decision about one exact workstation, slot and project.
 * No credential, SSH handle or proposal is saved in the decision. */
internal class ProjectReview(
    val owner: Computer, val project: HostedWorkspace, val byKey: Boolean, val reconnect: Boolean,
    private val started: Long, private val now: () -> Long
) {
    init {
        require(owner.pairedPhone.isNotEmpty() && owner.fingerprint.isNotEmpty() && (!reconnect || byKey))
    }
    private val answer = CompletableDeferred<Boolean>()
    private fun live() = (now() - started) in 0L until LIFETIME
    fun decide(join: Boolean) = answer.complete(join && live())
    suspend fun approved() = withTimeoutOrNull(LIFETIME) { answer.await() } == true && live()
    fun matches(selected: Computer?, contacts: List<Computer>, slot: Int): Boolean =
        live() && project.slot == slot && selected == owner && contacts.any {
            it.sameSessionOwner(owner) && it.host == owner.host && it.altHost == owner.altHost
        }
    companion object { const val LIFETIME = 45_000L }
}
