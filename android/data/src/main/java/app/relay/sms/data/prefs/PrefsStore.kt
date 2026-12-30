package app.relay.sms.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.relayDataStore: DataStore<Preferences> by preferencesDataStore(name = "relay_prefs")

/**
 * DataStore Preferences wrapper for non-secret device state.
 * Frozen keys (wire Android freezes): `server_url`, `device_id`,
 * `credential_enc`. The credential value held here is the Keystore-sealed
 * blob from [SecretStore] — never plaintext.
 */
class PrefsStore(private val dataStore: DataStore<Preferences>) {
    constructor(context: Context) : this(context.applicationContext.relayDataStore)

    val serverUrl: Flow<String?> = dataStore.data.map { it[KEY_SERVER_URL] }

    val deviceId: Flow<String?> = dataStore.data.map { it[KEY_DEVICE_ID] }

    val credentialEnc: Flow<String?> = dataStore.data.map { it[KEY_CREDENTIAL_ENC] }

    /** Epoch-ms of the last successful device heartbeat (health verdict input, M4 T4). */
    val lastHeartbeatAt: Flow<Long?> = dataStore.data.map { it[KEY_LAST_HEARTBEAT_AT] }

    /**
     * LAN mode (default off): when on, plain `http://` server URLs are
     * permitted (trusted local network only); when off the API client
     * rejects cleartext base URLs. `https://` is always permitted.
     */
    val lanMode: Flow<Boolean> = dataStore.data.map { it[KEY_LAN_MODE] ?: false }

    /** Epoch-ms of the last self-update feed check attempt (direct flavor auto-check, M6 Task 3). */
    val lastUpdateCheckAt: Flow<Long?> = dataStore.data.map { it[KEY_LAST_UPDATE_CHECK_AT] }

    suspend fun setServerUrl(value: String?) {
        dataStore.edit { prefs -> if (value == null) prefs.remove(KEY_SERVER_URL) else prefs[KEY_SERVER_URL] = value }
    }

    suspend fun setDeviceId(value: String?) {
        dataStore.edit { prefs -> if (value == null) prefs.remove(KEY_DEVICE_ID) else prefs[KEY_DEVICE_ID] = value }
    }

    suspend fun setCredentialEnc(value: String?) {
        dataStore.edit { prefs -> if (value == null) prefs.remove(KEY_CREDENTIAL_ENC) else prefs[KEY_CREDENTIAL_ENC] = value }
    }

    suspend fun setLastHeartbeatAt(value: Long?) {
        dataStore.edit { prefs -> if (value == null) prefs.remove(KEY_LAST_HEARTBEAT_AT) else prefs[KEY_LAST_HEARTBEAT_AT] = value }
    }

    suspend fun setLanMode(value: Boolean) {
        dataStore.edit { prefs -> prefs[KEY_LAN_MODE] = value }
    }

    suspend fun setLastUpdateCheckAt(value: Long?) {
        dataStore.edit { prefs -> if (value == null) prefs.remove(KEY_LAST_UPDATE_CHECK_AT) else prefs[KEY_LAST_UPDATE_CHECK_AT] = value }
    }

    companion object {
        val KEY_SERVER_URL: Preferences.Key<String> = stringPreferencesKey("server_url")
        val KEY_DEVICE_ID: Preferences.Key<String> = stringPreferencesKey("device_id")
        val KEY_CREDENTIAL_ENC: Preferences.Key<String> = stringPreferencesKey("credential_enc")
        val KEY_LAST_HEARTBEAT_AT: Preferences.Key<Long> = longPreferencesKey("last_heartbeat_at")
        val KEY_LAN_MODE: Preferences.Key<Boolean> = booleanPreferencesKey("lan_mode")
        val KEY_LAST_UPDATE_CHECK_AT: Preferences.Key<Long> = longPreferencesKey("last_update_check_at")
    }
}
