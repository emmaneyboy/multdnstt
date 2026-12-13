package com.emmaneyboy.multdnstt.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.emmaneyboy.multdnstt.data.model.AppState
import com.emmaneyboy.multdnstt.data.model.defaultResolvers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

private val Context.multdnsttStore by preferencesDataStore(name = "multdnstt_store")

/**
 * Single source of truth for profiles, resolvers, clones, composites and
 * settings. One JSON document keeps import/export and cross-entity edits
 * atomic.
 */
class AppRepository(context: Context) {

    private val appContext = context.applicationContext
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val stateKey = stringPreferencesKey("state_json")
    private val mutex = Mutex()

    private val _state = MutableStateFlow(AppState())
    val state: StateFlow<AppState> = _state.asStateFlow()

    @Volatile
    private var loaded = false

    suspend fun ensureLoaded() {
        mutex.withLock {
            if (loaded) return
            val prefs = runCatching { appContext.multdnsttStore.data.first() }.getOrNull()
            val raw = prefs?.get(stateKey)
            val restored = raw?.let {
                runCatching { json.decodeFromString<AppState>(it) }.getOrNull()
            }
            val initial = (restored ?: AppState()).let { state ->
                if (state.resolvers.isEmpty()) state.copy(resolvers = defaultResolvers()) else state
            }
            _state.value = initial
            loaded = true
        }
    }

    suspend fun mutate(transform: (AppState) -> AppState) {
        ensureLoaded()
        mutex.withLock {
            val next = transform(_state.value)
            _state.value = next
            runCatching {
                appContext.multdnsttStore.edit { prefs ->
                    prefs[stateKey] = json.encodeToString(AppState.serializer(), next)
                }
            }
        }
    }

    suspend fun replaceState(state: AppState) {
        ensureLoaded()
        mutex.withLock {
            _state.value = state
            appContext.multdnsttStore.edit { prefs ->
                prefs[stateKey] = json.encodeToString(AppState.serializer(), state)
            }
        }
    }

    fun exportBackup(): String = json.encodeToString(
        com.emmaneyboy.multdnstt.data.model.AppBackup.serializer(),
        com.emmaneyboy.multdnstt.data.model.AppBackup(state = _state.value),
    )

    fun prettyBackup(): String {
        val pretty = Json {
            prettyPrint = true
            encodeDefaults = true
            ignoreUnknownKeys = true
        }
        return pretty.encodeToString(
            com.emmaneyboy.multdnstt.data.model.AppBackup.serializer(),
            com.emmaneyboy.multdnstt.data.model.AppBackup(state = _state.value),
        )
    }

    fun decodeBackup(raw: String): Result<AppState> = runCatching {
        val trimmed = raw.trim()
        when {
            trimmed.startsWith("multdnstt://") -> {
                val payload = trimmed.substringAfter("multdnstt://config/")
                android.util.Base64.decode(payload, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP)
                    .toString(Charsets.UTF_8)
                    .let { decodeStateOrBackup(it) }
            }

            else -> decodeStateOrBackup(trimmed)
        }
    }

    private fun decodeStateOrBackup(raw: String): AppState {
        // AppBackup requires the "state" field, so it cannot be confused with
        // a raw AppState document. Try the wrapper first.
        val backup = runCatching {
            json.decodeFromString(com.emmaneyboy.multdnstt.data.model.AppBackup.serializer(), raw)
        }.getOrNull()
        if (backup != null) return backup.state
        return json.decodeFromString(AppState.serializer(), raw)
    }

    fun shareString(): String {
        val encoded = android.util.Base64.encodeToString(
            exportBackup().toByteArray(Charsets.UTF_8),
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP,
        )
        return "multdnstt://config/$encoded"
    }
}
