package app.codeg.android.core.common

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Whether the app is on screen, driven by the single activity's start/stop. A stop that is
 * only a configuration change (rotation, a locale switch's `recreate()`) is not going to the
 * background: the next instance starts right away, and reconnecting for it would be churn.
 */
@Singleton
class AppForeground @Inject constructor() {
    private val _isForeground = MutableStateFlow(false)
    val isForeground: StateFlow<Boolean> = _isForeground.asStateFlow()

    /** Each return to the foreground after having been in the background — not the
     *  foreground the collector found on starting. */
    val returns: Flow<Unit> = isForeground.drop(1).filter { it }.map { }

    fun onStart() {
        _isForeground.value = true
    }

    fun onStop(changingConfigurations: Boolean) {
        if (!changingConfigurations) _isForeground.value = false
    }
}
