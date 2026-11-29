package app.codeg.android.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.codeg.android.core.data.ServerCapabilities
import app.codeg.android.core.data.ServerRepository
import app.codeg.android.core.data.VersionStatus
import app.codeg.android.core.datastore.AppSettings
import app.codeg.android.core.datastore.AppSettingsStore
import app.codeg.android.core.datastore.ThemeMode
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Backs the Settings tab: live appearance prefs + the About server/version info. */
@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val appSettingsStore: AppSettingsStore,
    repository: ServerRepository,
    private val capabilities: ServerCapabilities,
) : ViewModel() {

    val settings: StateFlow<AppSettings> =
        appSettingsStore.settings.stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())

    /** The selected server and its version as [ServerCapabilities] knows it — the same
     *  answer every gated action decides on, rather than a `/health` of its own. */
    val about: StateFlow<AboutInfo> =
        combine(repository.selectedProfile, capabilities.current) { profile, caps ->
            AboutInfo(
                serverName = profile?.name,
                serverVersion = (caps.status as? VersionStatus.Known)?.raw,
                versionStatus = caps.status,
                belowMinimum = caps.isBelowMinimum,
            )
        }.stateIn(viewModelScope, SharingStarted.Eagerly, AboutInfo())

    /** Ask `/health` again. */
    fun retryServerVersion() = capabilities.retry()

    fun setThemeMode(mode: ThemeMode) = viewModelScope.launch { appSettingsStore.setThemeMode(mode) }
    fun setAccent(accentId: String) = viewModelScope.launch { appSettingsStore.setAccent(accentId) }
    fun setChatHtmlRendering(enabled: Boolean) = viewModelScope.launch { appSettingsStore.setChatHtmlRendering(enabled) }
}

data class AboutInfo(
    val serverName: String? = null,
    val serverVersion: String? = null,
    val versionStatus: VersionStatus = VersionStatus.NoServer,
    val belowMinimum: Boolean = false,
)
