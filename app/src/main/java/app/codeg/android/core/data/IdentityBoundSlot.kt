package app.codeg.android.core.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.launch

/**
 * One pending confirmation — an open two-step delete, a board action's dialog — bound to the
 * connection it was opened on. It closes by itself the moment the selected connection's
 * identity changes: a confirmation shown for one server must never be answered against
 * another (sync plan §3.1).
 *
 * Hold one per dialog in a ViewModel; show the dialog while [value] is non-null and send with
 * [snapshot] (still check it with [ServerCapabilities.ensureCurrent] right before sending —
 * the identity can change between the tap and the request).
 */
class IdentityBoundSlot<T : Any>(scope: CoroutineScope, private val capabilities: ServerCapabilities) {
    private class Bound<T : Any>(val value: T, val snapshot: CapabilitySnapshot)

    private val bound = MutableStateFlow<Bound<T>?>(null)

    /** The pending value, or null when nothing is open (or it was invalidated). */
    val value: StateFlow<T?> = bound.map { it?.value }.stateIn(scope, SharingStarted.Eagerly, null)

    init {
        scope.launch {
            capabilities.current.distinctUntilChangedBy { it.identity }.collect { now ->
                val open = bound.value ?: return@collect
                if (open.snapshot.identity != now.identity) bound.compareAndSet(open, null)
            }
        }
    }

    /** Open [value] on the current connection. False (nothing opened) when no server is
     *  selected. */
    fun open(value: T): Boolean {
        val snapshot = capabilities.snapshot() ?: return false
        bound.value = Bound(value, snapshot)
        return true
    }

    /** Replace the open value (e.g. a re-run preflight), keeping its connection. */
    fun update(value: T) {
        val open = bound.value ?: return
        bound.value = Bound(value, open.snapshot)
    }

    fun close() {
        bound.value = null
    }

    /** The connection the open value was opened on, while it is still the current one. */
    fun snapshot(): CapabilitySnapshot? = bound.value?.snapshot?.takeIf { capabilities.isCurrent(it) }
}
