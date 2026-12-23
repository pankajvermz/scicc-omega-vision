package com.scicc.omega.vision.engine

import com.scicc.omega.vision.data.ImageObservation
import java.util.Locale

/**
 * Search over the stored analysis record of every image: file name, AI summary, OCR text,
 * AI keywords, objects/scenes, on-device labels and category.
 */
object ImageSearch {

    private val splitter = Regex("[^a-z0-9]+")

    private val searchStop = setOf("the", "and", "of", "a", "an", "in", "on", "to")

    private val askStop = setOf(
        "the", "and", "for", "with", "what", "which", "how", "many", "show", "find", "all",
        "any", "are", "there", "images", "image", "photos", "photo", "pictures", "picture",
        "have", "has", "that", "this", "from", "about", "tell", "list", "give", "does", "did",
        "can", "you", "your", "please", "where", "when", "who", "them", "they", "these",
        "those", "into", "were", "was", "been", "not", "but", "gallery", "phone", "much"
    )

    private fun lower(s: String) = s.lowercase(Locale.ROOT)

    /** Words of a free-text question, without filler words (used to rank records for Ask AI). */
    fun questionTokens(question: String): List<String> =
        lower(question).split(splitter)
            .filter { it.length >= 3 && it !in askStop }
            .map { if (it.length > 3 && it.endsWith("s")) it.dropLast(1) else it }
            .distinct()

    private fun searchTokens(query: String): List<String> =
        lower(query).split(splitter).filter { it.isNotEmpty() && it !in searchStop }.distinct()

    private class Fields(o: ImageObservation) {
        val name = lower(o.displayName)
        val keywords = lower(o.keywords)
        val summary = lower(o.summary)
        val objects = lower(o.objectsAndScenes)
        val labels = lower(o.rawLabels)
        val category = lower(o.category)
        val ocr = lower(o.ocrText)
        val folder = lower(o.bucketName)
    }

    private fun tokenScore(f: Fields, t: String): Double {
        var s = 0.0
        if (f.name.contains(t)) s += 3.0
        if (f.keywords.contains(t)) s += 3.0
        if (f.summary.contains(t)) s += 2.5
        if (f.labels.contains(t)) s += 2.5
        if (f.objects.contains(t)) s += 2.0
        if (f.category.contains(t)) s += 2.0
        if (f.ocr.contains(t)) s += 1.5
        if (f.folder.contains(t)) s += 0.5
        return s
    }

    private fun phraseHit(f: Fields, phrase: String): Boolean =
        f.ocr.contains(phrase) || f.summary.contains(phrase) || f.keywords.contains(phrase) ||
            f.name.contains(phrase) || f.objects.contains(phrase)

    /**
     * Images matching [query]: the whole phrase appears in a field, or every word appears somewhere.
     * [expansion] (AI-suggested related terms) adds images that match any of those terms.
     */
    fun search(
        all: List<ImageObservation>,
        query: String,
        expansion: Collection<String> = emptyList()
    ): List<ImageObservation> {
        val phrase = lower(query).trim()
        val tokens = searchTokens(query)
        if (phrase.isEmpty() || tokens.isEmpty()) return emptyList()
        val extra = expansion.map { lower(it).trim() }.filter { it.isNotEmpty() }.distinct()
        val scored = ArrayList<Pair<ImageObservation, Double>>()
        for (o in all) {
            val f = Fields(o)
            var score = 0.0
            val phraseMatch = phraseHit(f, phrase)
            val perToken = tokens.map { tokenScore(f, it) }
            val allTokens = perToken.all { it > 0.0 }
            if (phraseMatch) score += 10.0
            if (allTokens) score += perToken.sum()
            if (!phraseMatch && !allTokens && extra.isNotEmpty()) {
                val hits = extra.count { e -> phraseHit(f, e) || f.labels.contains(e) || f.category.contains(e) }
                if (hits > 0) score += hits.toDouble()
            }
            if (score > 0.0) scored.add(o to score)
        }
        return scored
            .sortedWith(compareByDescending<Pair<ImageObservation, Double>> { it.second }
                .thenByDescending { it.first.dateAddedSec })
            .map { it.first }
    }

    private fun rankScore(f: Fields, tokens: List<String>): Double = tokens.sumOf { tokenScore(f, it) }

    /** Records most relevant to a question first; ties go to the newest photo. */
    fun rank(question: String, all: List<ImageObservation>, limit: Int): List<ImageObservation> {
        val tokens = questionTokens(question)
        if (tokens.isEmpty()) return all.sortedByDescending { it.dateAddedSec }.take(limit)
        return all.map { it to rankScore(Fields(it), tokens) }
            .sortedWith(compareByDescending<Pair<ImageObservation, Double>> { it.second }
                .thenByDescending { it.first.dateAddedSec })
            .take(limit)
            .map { it.first }
    }

    /** Number of images and the best matches for the offline answer. */
    fun matches(question: String, all: List<ImageObservation>): List<ImageObservation> {
        val tokens = questionTokens(question)
        if (tokens.isEmpty()) return emptyList()
        return all.map { it to rankScore(Fields(it), tokens) }.filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<ImageObservation, Double>> { it.second }
                .thenByDescending { it.first.dateAddedSec })
            .map { it.first }
    }
}
