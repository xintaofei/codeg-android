package app.codeg.android.app

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.codeg.android.core.data.AttentionRegistry
import app.codeg.android.core.data.BlockingKind
import app.codeg.android.core.data.Capabilities
import app.codeg.android.core.data.ServerCapabilities
import app.codeg.android.core.data.ServerRepository
import app.codeg.android.core.datastore.AppSettings
import app.codeg.android.core.datastore.AppSettingsStore
import app.codeg.android.core.datastore.ServerProfile
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * App-level state: appearance settings (drives the theme) and the saved servers
 * + selection. Owns server-selection / deletion actions, and surfaces what is known about
 * the selected server's version (the upgrade / unconfirmed-version banner).
 */
@HiltViewModel
class AppViewModel @Inject constructor(
    private val serverRepository: ServerRepository,
    appSettingsStore: AppSettingsStore,
    private val serverCapabilities: ServerCapabilities,
    attention: AttentionRegistry,
) : ViewModel() {

    /** "Waiting for you" on the selected server: what the open session screens' connections are
     *  parked on, by conversation (U11 — no snapshot polling). */
    val attention: StateFlow<Map<Int, BlockingKind>> =
        combine(attention.entries, serverCapabilities.current) { entries, caps ->
            AttentionRegistry.forIdentity(entries, caps.identity)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** The selected server's capabilities. Injecting [ServerCapabilities] here also starts
     *  it — and the event hub it listens to — with the app. */
    val capabilities: StateFlow<Capabilities> = serverCapabilities.current

    /** Ask `/health` again (the banner's retry). */
    fun retryServerVersion() = serverCapabilities.retry()

    val settings: StateFlow<AppSettings> = appSettingsStore.settings
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())

    /** null = not loaded yet (show a splash); non-null = loaded (possibly empty). */
    val servers: StateFlow<List<ServerProfile>?> = serverRepository.profiles
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val selectedProfile: StateFlow<ServerProfile?> = serverRepository.selectedProfile
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun selectServer(id: String) {
        viewModelScope.launch { serverRepository.select(id) }
    }

    fun deleteServer(id: String) {
        viewModelScope.launch { serverRepository.delete(id) }
    }
}
