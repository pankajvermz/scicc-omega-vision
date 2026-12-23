package com.scicc.omega.vision.data

import java.util.Locale

/**
 * Local full-text search over the stored analysis records: file name, summary, OCR text,
 * keywords, objects/scenes, on-device labels and category.
 */
object SearchIndex {

    private fun norm(s: String): String = s.lowercase(Locale.ROOT)

    private fun terms(query: String): List<String> =
        norm(query).split(Regex("\\s+")).map { it.trim() }.filter { it.isNotEmpty() }

    private class Fields(o: ImageObservation) {
        val name = norm(o.displayName)
        val keywords = norm(o.keywordList().joinToString(" ") + " " + o.rawLabels)
        val summary = norm(o.summary + " " + o.objectsAndScenes)
        val ocr = norm(o.ocrText)
        val category = norm(o.category + " " + o.bucketName)
        val all = "$name $keywords $summary $ocr $category"
    }

    /** Score > 0 means the image matches. The whole phrase, or every word, must be found. */
    private fun score(f: Fields, query: String): Double {
        val q = norm(query).trim()
        if (q.isEmpty()) return 0.0
        val words = terms(query)
        var s = 0.0
        if (f.all.contains(q)) {
            if (f.name.contains(q)) s += 6.0
            if (f.keywords.contains(q)) s += 5.0
            if (f.summary.contains(q)) s += 3.0
            if (f.ocr.contains(q)) s += 3.0
            if (f.category.contains(q)) s += 2.0
        }
        if (words.all { f.all.contains(it) }) {
            for (w in words) {
                if (f.name.contains(w)) s += 3.0
                if (f.keywords.contains(w)) s += 2.5
                if (f.summary.contains(w)) s += 1.5
                if (f.ocr.contains(w)) s += 1.0
                if (f.category.contains(w)) s += 1.0
            }
        }
        return s
    }

    /** [expansions] are extra terms (optional AI query expansion); any one of them may match. */
    fun search(
        all: List<ImageObservation>,
        query: String,
        expansions: List<String> = emptyList()
    ): List<ImageObservation> {
        if (query.isBlank()) return emptyList()
        val scored = ArrayList<Pair<ImageObservation, Double>>()
        for (o in all) {
            val f = Fields(o)
            var s = score(f, query)
            for (e in expansions) s = maxOf(s, score(f, e) * 0.6)
            if (s > 0) scored.add(o to s)
        }
        return scored.sortedWith(
            compareByDescending<Pair<ImageObservation, Double>> { it.second }
                .thenByDescending { it.first.dateAddedSec }
        ).map { it.first }
    }
}
