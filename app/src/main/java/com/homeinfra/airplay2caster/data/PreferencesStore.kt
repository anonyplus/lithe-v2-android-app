package com.homeinfra.airplay2caster.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.homeinfra.airplay2caster.control.MiniJson
import com.homeinfra.airplay2caster.discovery.SpeakerDevice
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

data class SpeakerGroup(
    val id: String,
    val name: String,
    val speakerIds: List<String>
)

internal fun decodeSpeakerGroups(raw: String?): List<SpeakerGroup> {
    if (raw.isNullOrBlank()) return emptyList()
    return runCatching {
        val arr = MiniJson.parse(raw) as? List<*> ?: return emptyList()
        buildList {
            val seenIds = HashSet<String>()
            for (item in arr) {
                val obj = item as? Map<*, *> ?: continue
                val id = (obj["id"] as? String)?.trim().orEmpty()
                val name = (obj["name"] as? String)?.trim().orEmpty()
                if (id.isEmpty() || name.isEmpty() || !seenIds.add(id)) continue
                val idsRaw = obj["speakerIds"] as? List<*> ?: continue
                val memberIds = LinkedHashSet<String>()
                for (entry in idsRaw) {
                    val sid = (entry as? String)?.trim().orEmpty()
                    if (sid.isNotEmpty()) memberIds.add(sid)
                }
                if (memberIds.isNotEmpty()) {
                    add(SpeakerGroup(id = id, name = name, speakerIds = memberIds.toList()))
                }
            }
        }
    }.getOrDefault(emptyList())
}

internal fun encodeSpeakerGroups(groups: List<SpeakerGroup>): String {
    val payload = groups.mapNotNull { group ->
        val name = group.name.trim()
        val id = group.id.trim()
        val members = group.speakerIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (id.isEmpty() || name.isEmpty() || members.isEmpty()) {
            null
        } else {
            mapOf("id" to id, "name" to name, "speakerIds" to members)
        }
    }
    return MiniJson.stringify(payload)
}

internal fun decodeSpeakerOrder(raw: String?): List<String> {
    if (raw.isNullOrBlank()) return emptyList()
    return runCatching {
        val arr = MiniJson.parse(raw) as? List<*> ?: return emptyList()
        buildList {
            val seen = HashSet<String>()
            for (entry in arr) {
                val id = (entry as? String)?.trim().orEmpty()
                if (id.isNotEmpty() && seen.add(id)) {
                    add(id)
                }
            }
        }
    }.getOrDefault(emptyList())
}

internal fun encodeSpeakerOrder(order: List<String>): String {
    val clean = buildList {
        val seen = HashSet<String>()
        for (entry in order) {
            val id = entry.trim()
            if (id.isNotEmpty() && seen.add(id)) {
                add(id)
            }
        }
    }
    return MiniJson.stringify(clean)
}

internal fun sortSpeakersByCustomOrder(
    speakers: List<SpeakerDevice>,
    customOrder: List<String>
): List<SpeakerDevice> {
    if (customOrder.isEmpty()) {
        return speakers.sortedWith(compareBy<SpeakerDevice> { it.name.lowercase() }.thenBy { it.id })
    }
    val rank = HashMap<String, Int>(customOrder.size)
    customOrder.forEachIndexed { index, id ->
        if (id !in rank) rank[id] = index
    }
    return speakers.sortedWith(
        compareBy<SpeakerDevice> { rank[it.id] ?: Int.MAX_VALUE }
            .thenBy { it.name.lowercase() }
            .thenBy { it.id }
    )
}

internal fun mergeReorderedSpeakerOrder(
    visibleOrderedIds: List<String>,
    existingSavedOrder: List<String>
): List<String> {
    val result = ArrayList<String>(visibleOrderedIds.size + existingSavedOrder.size)
    val seen = HashSet<String>()
    for (entry in visibleOrderedIds) {
        val id = entry.trim()
        if (id.isNotEmpty() && seen.add(id)) {
            result.add(id)
        }
    }
    for (entry in existingSavedOrder) {
        val id = entry.trim()
        if (id.isNotEmpty() && seen.add(id)) {
            result.add(id)
        }
    }
    return result
}

private val Context.dataStore by preferencesDataStore(name = "airplay2_caster_prefs")

class PreferencesStore(private val context: Context) {
    val autoCheckUpdates = context.dataStore.data.map {
        it[booleanPreferencesKey("auto_check_updates")] ?: true
    }

    suspend fun saveAutoCheckUpdates(enabled: Boolean) {
        context.dataStore.edit { it[booleanPreferencesKey("auto_check_updates")] = enabled }
    }

    val micDamping = context.dataStore.data.map {
        (it[intPreferencesKey("mic_damping")] ?: 95).coerceIn(0, 100)
    }
    val micLevel = context.dataStore.data.map {
        (it[intPreferencesKey("mic_level")] ?: 100).coerceIn(0, 200)
    }

    suspend fun saveMicDamping(value: Int) {
        context.dataStore.edit { it[intPreferencesKey("mic_damping")] = value.coerceIn(0, 100) }
    }
    suspend fun saveMicLevel(value: Int) {
        context.dataStore.edit { it[intPreferencesKey("mic_level")] = value.coerceIn(0, 200) }
    }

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
        context.dataStore.edit { it[stringPreferencesKey("speakerd_token_$deviceId")] = token.trim()
            it.remove(stringPreferencesKey("speakerd_grant_$deviceId")) }
    }

    fun observeManagementPinning(deviceId: String): Flow<String?> =
        context.dataStore.data.map { it[stringPreferencesKey("speakerd_fingerprint_$deviceId")] }

    suspend fun saveManagementCredential(deviceId: String, fingerprint: String, token: String, tokenId: String) {
        context.dataStore.edit {
            it[stringPreferencesKey("speakerd_fingerprint_$deviceId")] = fingerprint
            it[stringPreferencesKey("speakerd_token_$deviceId")] = token
            it[stringPreferencesKey("speakerd_grant_$deviceId")] = tokenId
            it.remove(stringPreferencesKey("speakerd_admin_token_$deviceId"))
        }
    }

    suspend fun grantId(deviceId: String) =
        context.dataStore.data.first()[stringPreferencesKey("speakerd_grant_$deviceId")]

    suspend fun forgetManagement(deviceId: String) {
        context.dataStore.edit {
            for (key in listOf("token", "grant", "admin_token", "fingerprint")) {
                it.remove(stringPreferencesKey("speakerd_${key}_$deviceId"))
            }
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

    fun observeQuickNotificationEnabled(): Flow<Boolean> =
        context.dataStore.data.map { it[booleanPreferencesKey("quick_notification_enabled")] ?: true }

    suspend fun saveQuickNotificationEnabled(enabled: Boolean) {
        context.dataStore.edit { it[booleanPreferencesKey("quick_notification_enabled")] = enabled }
    }

    /** 0 = Auto (responsive by screen width), 1 = List, 2..5 = fixed grid columns. */
    fun observeSpeakerLayoutColumns(): Flow<Int> =
        context.dataStore.data.map { (it[intPreferencesKey("speaker_layout_columns")] ?: 0).coerceIn(0, 5) }

    suspend fun saveSpeakerLayoutColumns(columns: Int) {
        context.dataStore.edit { it[intPreferencesKey("speaker_layout_columns")] = columns.coerceIn(0, 5) }
    }

    fun observeSpeakerGroups(): Flow<List<SpeakerGroup>> =
        context.dataStore.data.map { decodeSpeakerGroups(it[stringPreferencesKey("speaker_groups_json")]) }

    suspend fun saveSpeakerGroups(groups: List<SpeakerGroup>) {
        context.dataStore.edit {
            it[stringPreferencesKey("speaker_groups_json")] = encodeSpeakerGroups(groups)
        }
    }

    fun observeSpeakerOrder(): Flow<List<String>> =
        context.dataStore.data.map { decodeSpeakerOrder(it[stringPreferencesKey("speaker_order_json")]) }

    suspend fun saveSpeakerOrder(order: List<String>) {
        context.dataStore.edit {
            it[stringPreferencesKey("speaker_order_json")] = encodeSpeakerOrder(order)
        }
    }

    suspend fun clearSpeakerOrder() {
        context.dataStore.edit {
            it.remove(stringPreferencesKey("speaker_order_json"))
        }
    }
}
