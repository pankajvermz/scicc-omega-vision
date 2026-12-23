package com.scicc.omega.vision.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore by preferencesDataStore(name = "scicc_settings")

class SettingsStore(context: Context) {
    private val store = context.applicationContext.settingsDataStore

    val apiKey: Flow<String> = store.data.map { SecretBox.decrypt(it[KEY_API] ?: "") }
    val useWebSearch: Flow<Boolean> = store.data.map { it[KEY_WEB] ?: true }

    /** Gemini looks at every photo once to build its searchable record (uploads the photos). */
    val deepAnalysis: Flow<Boolean> = store.data.map { it[KEY_DEEP] ?: true }

    suspend fun setDeepAnalysis(value: Boolean) {
        store.edit { it[KEY_DEEP] = value }
    }

    suspend fun setApiKey(value: String) {
        store.edit { it[KEY_API] = SecretBox.encrypt(value) }
    }

    suspend fun setUseWebSearch(value: Boolean) {
        store.edit { it[KEY_WEB] = value }
    }

    private companion object {
        val KEY_API = stringPreferencesKey("gemini_api_key")
        val KEY_DEEP = booleanPreferencesKey("deep_analysis")
        val KEY_WEB = booleanPreferencesKey("use_web_search")
    }
}
