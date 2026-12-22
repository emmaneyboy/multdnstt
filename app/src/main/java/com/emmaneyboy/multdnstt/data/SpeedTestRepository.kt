package com.emmaneyboy.multdnstt.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.emmaneyboy.multdnstt.data.model.SpeedTestHistory
import com.emmaneyboy.multdnstt.data.model.SpeedTestPreferences
import com.emmaneyboy.multdnstt.data.model.SpeedTestResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

private val Context.speedTestStore by preferencesDataStore(name = "speedtest_store")

/**
 * Speedtest preferences and result history in their own Preferences DataStore.
 * Kept separate from AppRepository so history writes never touch the engine
 * config, reconcile, or profile export/import.
 */
class SpeedTestRepository(context: Context) {

    private val appContext = context.applicationContext
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val historyKey = stringPreferencesKey("speedtest_json")
    private val mutex = Mutex()

    private val _state = MutableStateFlow(SpeedTestHistory())
    val state: StateFlow<SpeedTestHistory> = _state.asStateFlow()

    @Volatile
    private var loaded = false

    suspend fun ensureLoaded() {
        mutex.withLock {
            if (loaded) return
            val prefs = runCatching { appContext.speedTestStore.data.first() }.getOrNull()
            val raw = prefs?.get(historyKey)
            val restored = raw?.let {
                runCatching { json.decodeFromString<SpeedTestHistory>(it) }.getOrNull()
            }
            _state.value = restored ?: SpeedTestHistory()
            loaded = true
        }
    }

    private suspend fun mutate(transform: (SpeedTestHistory) -> SpeedTestHistory) {
        ensureLoaded()
        mutex.withLock {
            val current = _state.value
            val next = transform(current)
            if (next == current) return@withLock
            appContext.speedTestStore.edit { prefs ->
                prefs[historyKey] = json.encodeToString(SpeedTestHistory.serializer(), next)
            }
            _state.value = next
        }
    }

    suspend fun addResult(result: SpeedTestResult) {
        mutate { history ->
            history.copy(
                results = (listOf(result) + history.results).take(SpeedTestHistory.MAX_RESULTS),
            )
        }
    }

    suspend fun clearResults() {
        mutate { history -> history.copy(results = emptyList()) }
    }

    suspend fun updatePreferences(transform: (SpeedTestPreferences) -> SpeedTestPreferences) {
        mutate { history ->
            val next = transform(history.preferences)
            history.copy(
                preferences = next.copy(
                    streams = next.streams.coerceIn(1, 8),
                    durationSec = next.durationSec.coerceIn(5, 20),
                ),
            )
        }
    }
}
