package app.codeg.android.core.datastore

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import app.codeg.android.feature.tasks.TaskBoardFilter
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/** The to-do board's filter, kept per server profile — folder ids are a server's own. The search is never kept. */
@Singleton
class TaskBoardFilterStore @Inject constructor(
    private val dataStore: DataStore<Preferences>,
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun filter(profileId: String): TaskBoardFilter =
        dataStore.data.first()[key(profileId)]
            ?.let { runCatching { json.decodeFromString(TaskBoardFilter.serializer(), it) }.getOrNull() }
            ?: TaskBoardFilter.DEFAULT

    suspend fun save(profileId: String, filter: TaskBoardFilter) {
        dataStore.edit { prefs ->
            if (filter != TaskBoardFilter.DEFAULT) prefs[key(profileId)] = json.encodeToString(TaskBoardFilter.serializer(), filter)
            else prefs.remove(key(profileId))
        }
    }

    private fun key(profileId: String) = stringPreferencesKey("task_board_filter:$profileId")
}
