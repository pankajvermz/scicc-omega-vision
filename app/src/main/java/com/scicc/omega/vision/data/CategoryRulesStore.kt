package com.scicc.omega.vision.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

data class KeywordRule(val keyword: String, val category: String)

/** What the user taught the app (through chat). Stored privately on the device only. */
data class CategoryRules(
    val keywordRules: List<KeywordRule> = emptyList(),
    val renames: Map<String, String> = emptyMap(),
    val overrides: Map<String, String> = emptyMap()
) {
    fun isEmpty(): Boolean = keywordRules.isEmpty() && renames.isEmpty() && overrides.isEmpty()
}

class CategoryRulesStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("category_rules", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(load())
    val rules: StateFlow<CategoryRules> = state.asStateFlow()

    @Synchronized
    fun update(block: (CategoryRules) -> CategoryRules) {
        val next = block(state.value)
        state.value = next
        save(next)
    }

    private fun load(): CategoryRules = try {
        val o = JSONObject(prefs.getString(KEY, "{}") ?: "{}")
        val kr = o.optJSONArray("keywords") ?: JSONArray()
        val keywords = List(kr.length()) {
            val item = kr.getJSONObject(it)
            KeywordRule(item.getString("k"), item.getString("c"))
        }
        fun map(name: String): Map<String, String> {
            val m = o.optJSONObject(name) ?: return emptyMap()
            return m.keys().asSequence().associateWith { k -> m.getString(k) }
        }
        CategoryRules(keywords, map("renames"), map("overrides"))
    } catch (e: Exception) {
        CategoryRules()
    }

    private fun save(r: CategoryRules) {
        val o = JSONObject()
        val kr = JSONArray()
        r.keywordRules.forEach { kr.put(JSONObject().put("k", it.keyword).put("c", it.category)) }
        o.put("keywords", kr)
        o.put("renames", JSONObject(r.renames as Map<*, *>))
        o.put("overrides", JSONObject(r.overrides as Map<*, *>))
        prefs.edit().putString(KEY, o.toString()).apply()
    }

    private companion object {
        const val KEY = "json"
    }
}
