package com.scicc.omega.vision.engine

import com.scicc.omega.vision.data.CategoryRules
import com.scicc.omega.vision.data.ImageObservation
import java.util.Locale

/**
 * Turns raw per-photo analysis into the final categories shown in the app:
 * 1. user corrections (per photo, keyword rules, renames) always win
 * 2. specific categories with fewer than MIN_COUNT photos fold into their parent
 * 3. any remaining category with fewer than MIN_COUNT photos becomes Uncategorized
 */
object CategoryOrganizer {
    const val MIN_COUNT = 3
    private val nonAlnum = Regex("[^a-z0-9]+")

    fun normalize(text: String): String =
        " " + text.lowercase(Locale.ROOT).replace(nonAlnum, " ").trim() + " "

    fun keywordMatches(haystack: String, keyword: String): Boolean {
        val k = keyword.lowercase(Locale.ROOT).replace(nonAlnum, " ").trim()
        if (k.isEmpty()) return false
        val variants = setOf(k, k.removeSuffix("s"), k + "s").filter { it.isNotEmpty() }
        return variants.any { haystack.contains(" $it ") }
    }

    private fun haystack(o: ImageObservation): String =
        normalize("${o.rawLabels} ${o.keywords} ${o.ocrText} ${o.displayName} ${o.bucketName}")

    fun organize(raw: List<ImageObservation>, rules: CategoryRules): List<ImageObservation> {
        if (raw.isEmpty()) return raw
        fun rename(c: String): String {
            var cur = c
            repeat(5) { cur = rules.renames[cur] ?: return cur }
            return cur
        }
        val pinned = HashSet<String>()
        val assigned = HashMap<String, String>()
        for (o in raw) {
            val override = rules.overrides[o.uri]
            if (override != null) {
                assigned[o.uri] = rename(override)
                pinned.add(o.uri)
                continue
            }
            val text = if (rules.keywordRules.isEmpty()) "" else haystack(o)
            val rule = rules.keywordRules.lastOrNull { keywordMatches(text, it.keyword) }
            if (rule != null) {
                assigned[o.uri] = rename(rule.category)
                pinned.add(o.uri)
            } else {
                assigned[o.uri] = rename(o.aiCategory.takeIf { it.isNotBlank() && o.aiConfidence >= 0.5f && !it.equals(CategoryClassifier.UNCATEGORIZED, true) } ?: o.categories().first())
            }
        }

        if (raw.size >= MIN_COUNT * 2) {
            var counts = assigned.values.groupingBy { it }.eachCount()
            for (o in raw) {
                if (o.uri in pinned) continue
                val cat = assigned.getValue(o.uri)
                val parent = CategoryClassifier.parentOf(cat)
                if (parent != null && (counts[cat] ?: 0) < MIN_COUNT) assigned[o.uri] = parent
            }
            counts = assigned.values.groupingBy { it }.eachCount()
            for (o in raw) {
                if (o.uri in pinned) continue
                val cat = assigned.getValue(o.uri)
                if (cat != CategoryClassifier.UNCATEGORIZED && (counts[cat] ?: 0) < MIN_COUNT) {
                    assigned[o.uri] = CategoryClassifier.UNCATEGORIZED
                }
            }
        }
        return raw.map { o ->
            val c = assigned.getValue(o.uri)
            if (c == o.category) o else o.copy(category = c)
        }
    }
}
