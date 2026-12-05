package com.homeinfra.airplay2caster.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "airplay2_caster_prefs")

class PreferencesStore(private val context: Context) {
    val micSensitivity: Flow<Int> = context.dataStore.data.map {
        (it[intPreferencesKey("mic_sensitivity")] ?: 50).coerceIn(0, 100)
    }

    suspend fun saveMicSensitivity(value: Int) {
        context.dataStore.edit { it[intPreferencesKey("mic_sensitivity")] = value.coerceIn(0, 100) }
    }

    suspend fun readSavedVolumesAndTrims(deviceIds: Collection<String>): Pair<Map<String, Float>, Map<String, Int>> {
        if (deviceIds.isEmpty()) return emptyMap<String, Float>() to emptyMap()
        val prefs = context.dataStore.data.first()
        val vols = HashMap<String, Float>(deviceIds.size)
        val trims = HashMap<String, Int>(deviceIds.size)
        for (id in deviceIds) {
            vols[id] = prefs[floatPreferencesKey("vol_$id")] ?: 0.8f
            trims[id] = prefs[intPreferencesKey("trim_$id")] ?: 0
        }
        return vols to trims
    }
    fun observeTrimMs(deviceId: String): Flow<Int> =
        context.dataStore.data.map { it[intPreferencesKey("trim_$deviceId")] ?: 0 }

    suspend fun saveTrimMs(deviceId: String, trimMs: Int) {
        context.dataStore.edit { it[intPreferencesKey("trim_$deviceId")] = trimMs.coerceIn(-100, 200) }
    }

    fun observeVolume(deviceId: String): Flow<Float> =
        context.dataStore.data.map { it[floatPreferencesKey("vol_$deviceId")] ?: 0.8f }

    suspend fun saveVolume(deviceId: String, volume: Float) {
        context.dataStore.edit { it[floatPreferencesKey("vol_$deviceId")] = volume.coerceIn(0f, 1f) }
    }

    fun observePin(deviceId: String): Flow<String?> =
        context.dataStore.data.map { it[stringPreferencesKey("pin_$deviceId")] }

    suspend fun savePin(deviceId: String, pin: String) {
        context.dataStore.edit { it[stringPreferencesKey("pin_$deviceId")] = pin }
    }

    fun observeHaWebhookUrl(): Flow<String> =
        context.dataStore.data.map { it[stringPreferencesKey("ha_webhook_url")] ?: "" }

    suspend fun saveHaWebhookUrl(url: String) {
        context.dataStore.edit { it[stringPreferencesKey("ha_webhook_url")] = url.trim() }
    }

    fun observeSpeakerdUrl(deviceId: String): Flow<String> =
        context.dataStore.data.map { it[stringPreferencesKey("speakerd_url_$deviceId")] ?: "" }

    suspend fun saveSpeakerdUrl(deviceId: String, url: String) {
        context.dataStore.edit { it[stringPreferencesKey("speakerd_url_$deviceId")] = url.trim() }
    }

    fun observeSpeakerdToken(deviceId: String): Flow<String> =
        context.dataStore.data.map { it[stringPreferencesKey("speakerd_token_$deviceId")] ?: "" }

    suspend fun saveSpeakerdToken(deviceId: String, token: String) {
        context.dataStore.edit { it[stringPreferencesKey("speakerd_token_$deviceId")] = token.trim() }
    }

    fun observeManagementPinning(deviceId: String): Flow<String?> =
        context.dataStore.data.map { it[stringPreferencesKey("speakerd_fingerprint_$deviceId")] }

    suspend fun saveManagementCredential(deviceId: String, fingerprint: String, token: String) {
        context.dataStore.edit {
            it[stringPreferencesKey("speakerd_fingerprint_$deviceId")] = fingerprint
            it[stringPreferencesKey("speakerd_token_$deviceId")] = token
        }
    }

    suspend fun clearManagementPinning(deviceId: String) {
        context.dataStore.edit { it.remove(stringPreferencesKey("speakerd_fingerprint_$deviceId")) }
    }

    fun observeSpeakerdAdminToken(deviceId: String): Flow<String> =
        context.dataStore.data.map { it[stringPreferencesKey("speakerd_admin_token_$deviceId")] ?: "" }

    suspend fun saveSpeakerdAdminToken(deviceId: String, adminToken: String) {
        context.dataStore.edit { it[stringPreferencesKey("speakerd_admin_token_$deviceId")] = adminToken.trim() }
    }

    suspend fun clearSpeakerdAdminToken(deviceId: String) {
        context.dataStore.edit { it.remove(stringPreferencesKey("speakerd_admin_token_$deviceId")) }
    }
}
