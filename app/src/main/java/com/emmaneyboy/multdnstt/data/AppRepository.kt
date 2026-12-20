package com.emmaneyboy.multdnstt.data

import android.content.Context
import android.util.Base64
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.emmaneyboy.multdnstt.data.model.AppBackup
import com.emmaneyboy.multdnstt.data.model.AppState
import com.emmaneyboy.multdnstt.data.model.Profile
import com.emmaneyboy.multdnstt.data.model.ProfileExport
import com.emmaneyboy.multdnstt.data.model.ResolverEntry
import com.emmaneyboy.multdnstt.data.model.defaultResolvers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

private val Context.multdnsttStore by preferencesDataStore(name = "multdnstt_store")

/** Resolver/app data recovered from an import payload. */
data class ImportedProfiles(
    val profiles: List<Profile>,
    val resolvers: List<ResolverEntry> = emptyList(),
)

/**
 * Single source of truth for profiles, resolvers, clones and settings. One
 * JSON document keeps cross-entity edits atomic.
 */
class AppRepository(context: Context) {

    private val appContext = context.applicationContext
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val prettyJson = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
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

    suspend fun mutate(transform: (AppState) -> AppState): Boolean {
        ensureLoaded()
        return mutex.withLock {
            val current = _state.value
            val next = transform(current)
            if (next == current) return@withLock false
            appContext.multdnsttStore.edit { prefs ->
                prefs[stateKey] = json.encodeToString(AppState.serializer(), next)
            }
            _state.value = next
            true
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

    /** Pretty JSON containing only the given profiles. */
    fun exportProfilesJson(profiles: List<Profile>): String = prettyJson.encodeToString(
        ProfileExport.serializer(),
        ProfileExport(profiles = profiles),
    )

    /** Shareable `multdnstt://profile/…` string containing only profiles. */
    fun profileShareString(profiles: List<Profile>): String {
        val encoded = Base64.encodeToString(
            exportProfilesJson(profiles).toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP,
        )
        return "multdnstt://profile/$encoded"
    }

    /**
     * Parses a profile export, a legacy full-config backup, or a raw AppState
     * document. Only profiles (and legacy resolver definitions) are returned;
     * clones and settings in old backups are deliberately ignored.
     */
    fun decodeProfiles(raw: String): Result<ImportedProfiles> = runCatching {
        val trimmed = raw.trim()
        val payload = when {
            trimmed.startsWith("multdnstt://profile/") ->
                decodeBase64(trimmed.removePrefix("multdnstt://profile/"))

            trimmed.startsWith("multdnstt://config/") ->
                decodeBase64(trimmed.removePrefix("multdnstt://config/"))

            else -> trimmed
        }
        val root = json.decodeFromString<JsonObject>(payload)
        when {
            // Raw AppState is checked before ProfileExport because both carry a
            // "profiles" array.
            root["schemaVersion"] != null -> {
                val state = json.decodeFromString<AppState>(payload)
                ImportedProfiles(profiles = state.profiles, resolvers = state.resolvers)
            }

            root["state"] != null -> {
                val state = json.decodeFromString<AppBackup>(payload).state
                ImportedProfiles(profiles = state.profiles, resolvers = state.resolvers)
            }

            root["profiles"] != null -> {
                val export = json.decodeFromString<ProfileExport>(payload)
                ImportedProfiles(profiles = export.profiles)
            }

            else -> error("payload does not contain any profiles")
        }
    }

    private fun decodeBase64(payload: String): String {
        val flags = Base64.URL_SAFE or Base64.NO_WRAP
        val bytes = runCatching { Base64.decode(payload, flags) }
            .recoverCatching { Base64.decode(payload, Base64.DEFAULT) }
            .getOrThrow()
        return bytes.toString(Charsets.UTF_8)
    }
}
