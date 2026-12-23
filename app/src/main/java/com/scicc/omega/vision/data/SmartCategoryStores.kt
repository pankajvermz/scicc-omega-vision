package com.scicc.omega.vision.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Strict validation: names coming from the network or from an AI model are never trusted as-is. */
object CategoryNames {
    private val validCategory = Regex("^[A-Za-z][A-Za-z0-9 &'-]{1,28}$")
    private val validKeyword = Regex("^[A-Za-z0-9][A-Za-z0-9 '-]{1,39}$")

    fun cleanCategory(raw: String?): String? {
        val t = raw?.trim()?.trim('"', '\'', '`', '*')?.trim() ?: return null
        return if (validCategory.matches(t)) t else null
    }

    fun cleanKeyword(raw: String?): String? {
        val t = raw?.trim() ?: return null
        return if (validKeyword.matches(t)) t else null
    }
}

/**
 * Category keyword rules published in the project repository (category_rules.json).
 * They only map keywords to category names, so they cannot change app behaviour beyond sorting.
 * User rules always win over these.
 */
class RemoteRulesStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("remote_rules", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(load())
    val rules: StateFlow<List<KeywordRule>> = state.asStateFlow()

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    suspend fun refreshIfStale() {
        val now = System.currentTimeMillis()
        if (now - prefs.getLong(KEY_LAST, 0L) < REFRESH_MS) return
        val fetched = withContext(Dispatchers.IO) { fetch() } ?: return
        state.value = fetched
        prefs.edit().putString(KEY_RULES, serialize(fetched)).putLong(KEY_LAST, now).apply()
    }

    private fun fetch(): List<KeywordRule>? = try {
        val request = Request.Builder().url(RULES_URL).header("Accept", "application/json").build()
        http.newCall(request).execute().use { response ->
            val body = response.body
            if (!response.isSuccessful || body == null) {
                null
            } else {
                val source = body.source()
                source.request(MAX_BYTES + 1)
                if (source.buffer.size > MAX_BYTES) null else parse(source.buffer.readUtf8())
            }
        }
    } catch (e: Exception) {
        null
    }

    private fun parse(text: String): List<KeywordRule>? {
        val root = JSONObject(text)
        if (root.optInt("schema") != 1) return null
        val arr = root.optJSONArray("keywords") ?: return null
        val out = ArrayList<KeywordRule>()
        for (i in 0 until minOf(arr.length(), MAX_RULES)) {
            val item = arr.optJSONObject(i) ?: continue
            val k = CategoryNames.cleanKeyword(item.optString("k")) ?: continue
            val c = CategoryNames.cleanCategory(item.optString("c")) ?: continue
            out.add(KeywordRule(k, c))
        }
        return out
    }

    private fun serialize(list: List<KeywordRule>): String {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("k", it.keyword).put("c", it.category)) }
        return arr.toString()
    }

    private fun load(): List<KeywordRule> = try {
        val arr = JSONArray(prefs.getString(KEY_RULES, "[]") ?: "[]")
        List(arr.length()) {
            val o = arr.getJSONObject(it)
            KeywordRule(o.getString("k"), o.getString("c"))
        }
    } catch (e: Exception) {
        emptyList()
    }

    private companion object {
        const val RULES_URL =
            "https://raw.githubusercontent.com/pankajvermz/scicc-omega-vision/main/category_rules.json"
        const val KEY_RULES = "rules"
        const val KEY_LAST = "last"
        const val REFRESH_MS = 12L * 60 * 60 * 1000
        const val MAX_BYTES = 64L * 1024
        const val MAX_RULES = 300
    }
}

/** Categories chosen online (Gemini) for photos the offline classifier could not place. */
class AiCategoryStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("ai_categories", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(load())

    /** uri -> category. A blank category means "asked, still unclear" so it is not asked again. */
    val map: StateFlow<Map<String, String>> = state.asStateFlow()

    @Synchronized
    fun put(uri: String, category: String) {
        val next = state.value + (uri to category)
        state.value = next
        prefs.edit().putString(KEY, JSONObject(next as Map<*, *>).toString()).apply()
    }

    @Synchronized
    fun clear() {
        state.value = emptyMap()
        prefs.edit().remove(KEY).apply()
    }

    private fun load(): Map<String, String> = try {
        val o = JSONObject(prefs.getString(KEY, "{}") ?: "{}")
        o.keys().asSequence().associateWith { k -> o.getString(k) }
    } catch (e: Exception) {
        emptyMap()
    }

    private companion object {
        const val KEY = "json"
    }
}
