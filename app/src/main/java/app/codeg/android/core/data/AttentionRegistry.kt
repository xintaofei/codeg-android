package app.codeg.android.core.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What a connection is parked on until the user answers (desktop `blocking-prompts.ts`): a
 * permission request, an `ask_user_question`, a plan approval — the three that resolve without
 * a new turn. Declared in precedence order, "hardest block first".
 */
enum class BlockingKind { PERMISSION, QUESTION, PLAN }

object BlockingPrompts {
    /** The one kind to show, or null when the connection waits on nobody. A question with no
     *  questions draws no card, so it asks nothing. */
    fun kindOf(permission: Boolean, questions: Int?, planApproval: Boolean): BlockingKind? = when {
        permission -> BlockingKind.PERMISSION
        questions != null && questions > 0 -> BlockingKind.QUESTION
        planApproval -> BlockingKind.PLAN
        else -> null
    }
}

/**
 * "Waiting for you", for the conversations this app holds a live connection to (U11): there is
 * no list-level waiting state on the server, and reading every running conversation's snapshot
 * (up to 2 MiB each) is not done. Each open session screen publishes what its connection is
 * parked on; a list row reads it here.
 *
 * Keyed by the server identity as well as the conversation id — the same id on another server
 * is another conversation — and by the publishing screen, so two screens on one conversation
 * don't erase each other's word.
 */
@Singleton
class AttentionRegistry @Inject constructor() {
    data class Key(val identity: ConnectionIdentity, val conversationId: Int)

    private val _entries = MutableStateFlow<Map<Key, Map<Long, BlockingKind>>>(emptyMap())

    /** Every published entry, by conversation and publisher. */
    val entries: StateFlow<Map<Key, Map<Long, BlockingKind>>> = _entries.asStateFlow()

    private var nextOwner = 0L

    /** A publisher's handle: each session screen takes one. */
    @Synchronized
    fun newOwner(): Long = ++nextOwner

    /** [owner] says [key] waits on [kind] — or on nothing, when null. */
    fun publish(owner: Long, key: Key?, kind: BlockingKind?) {
        _entries.update { current -> reduce(current, owner, key, kind) }
    }

    /** [owner] is gone: nothing it published stands. */
    fun withdraw(owner: Long) = publish(owner, null, null)

    companion object {
        /** [owner]'s word replaces whatever it said before, on any key. */
        internal fun reduce(
            current: Map<Key, Map<Long, BlockingKind>>,
            owner: Long,
            key: Key?,
            kind: BlockingKind?,
        ): Map<Key, Map<Long, BlockingKind>> {
            val out = HashMap<Key, Map<Long, BlockingKind>>()
            for ((k, owners) in current) {
                val rest = owners - owner
                if (rest.isNotEmpty()) out[k] = rest
            }
            if (key != null && kind != null) out[key] = (out[key] ?: emptyMap()) + (owner to kind)
            return if (out == current) current else out
        }

        /** What a list on [identity] shows: per conversation, the hardest block any screen
         *  reported. Nothing without a server. */
        fun forIdentity(entries: Map<Key, Map<Long, BlockingKind>>, identity: ConnectionIdentity?): Map<Int, BlockingKind> {
            if (identity == null) return emptyMap()
            return entries.asSequence()
                .filter { it.key.identity == identity }
                .mapNotNull { (k, owners) -> owners.values.minOrNull()?.let { k.conversationId to it } }
                .toMap()
        }
    }
}
