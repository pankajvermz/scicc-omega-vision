package com.scicc.omega.vision.engine

import java.util.Locale

/**
 * Weighted keyword + folder + OCR + face-count classifier. Fully offline.
 * An image can belong to several categories (best match first).
 */
object CategoryClassifier {
    const val DOCUMENTS = "Documents & Receipts"
    const val SCREENSHOTS = "Screenshots & Docs"
    const val PEOPLE = "People & Portraits"
    const val GROUPS = "Group Photos"
    const val NATURE = "Nature & Outdoors"
    const val FOOD = "Food & Drink"
    const val VEHICLES = "Vehicles & Transport"
    const val TECH = "Tech & Screens"
    const val ANIMALS = "Animals & Pets"
    const val PLACES = "Places & Buildings"
    const val UNCATEGORIZED = "Uncategorized"

    val ALL = listOf(
        DOCUMENTS, SCREENSHOTS, PEOPLE, GROUPS, NATURE, FOOD,
        VEHICLES, TECH, ANIMALS, PLACES, UNCATEGORIZED
    )

    private class Rule(val category: String, val weight: Float, val keywords: Set<String>)

    private val rules = listOf(
        Rule(
            DOCUMENTS, 1.2f,
            setOf(
                "document", "paper", "receipt", "invoice", "handwriting", "font", "text",
                "letter", "form", "certificate", "newspaper", "magazine", "poster",
                "whiteboard", "book", "notebook", "menu"
            )
        ),
        Rule(
            SCREENSHOTS, 1.2f,
            setOf(
                "screenshot", "user interface", "web page", "website", "web browser",
                "icon", "software", "multimedia"
            )
        ),
        Rule(
            PEOPLE, 1.2f,
            setOf(
                "person", "people", "face", "selfie", "smile", "portrait", "man", "woman",
                "boy", "girl", "child", "baby", "crowd", "hair", "beard", "human", "skin",
                "eyebrow", "forehead", "cheek", "lip", "wedding", "bride", "fashion",
                "dress", "suit", "toddler", "friendship", "team", "hand", "finger"
            )
        ),
        Rule(
            NATURE, 1.0f,
            setOf(
                "sky", "cloud", "mountain", "tree", "flower", "plant", "forest", "lake",
                "river", "sea", "beach", "ocean", "sunset", "sunrise", "grass", "landscape",
                "garden", "leaf", "waterfall", "snow", "sand", "field", "hill", "rock",
                "nature", "sunlight", "horizon", "wave", "petal", "sun", "moon", "valley"
            )
        ),
        Rule(
            FOOD, 1.1f,
            setOf(
                "food", "dish", "meal", "cuisine", "drink", "beverage", "coffee", "tea",
                "fruit", "vegetable", "pizza", "cake", "dessert", "bread", "breakfast",
                "lunch", "dinner", "salad", "burger", "snack", "chocolate", "cooking",
                "recipe", "ingredient", "juice", "wine", "beer", "cocktail", "tableware",
                "plate", "bowl", "cup"
            )
        ),
        Rule(
            VEHICLES, 1.1f,
            setOf(
                "car", "vehicle", "truck", "bus", "motorcycle", "bicycle", "bike", "train",
                "airplane", "aircraft", "boat", "ship", "wheel", "tire", "road", "taxi",
                "automotive", "scooter", "helicopter", "transport", "motor vehicle",
                "auto part", "van", "jeep"
            )
        ),
        Rule(
            TECH, 1.0f,
            setOf(
                "computer", "laptop", "monitor", "television", "phone", "mobile phone",
                "electronics", "gadget", "keyboard", "display", "tablet", "screen",
                "circuit", "technology", "camera", "headphones", "console", "cable", "robot"
            )
        ),
        Rule(
            ANIMALS, 1.2f,
            setOf(
                "dog", "cat", "bird", "animal", "pet", "horse", "fish", "cow", "puppy",
                "kitten", "wildlife", "insect", "butterfly", "reptile", "rabbit", "elephant",
                "lion", "tiger", "deer", "mammal", "fur", "snake", "duck", "monkey", "bear"
            )
        ),
        Rule(
            PLACES, 1.0f,
            setOf(
                "building", "architecture", "city", "house", "tower", "bridge", "skyscraper",
                "church", "temple", "street", "monument", "landmark", "castle", "facade",
                "window", "urban", "room", "interior", "apartment", "hotel", "mosque",
                "palace", "town", "skyline", "door", "furniture"
            )
        )
    )

    private val weakKeywords = setOf(
        "text", "font", "screen", "icon", "room", "window", "sky", "road", "form",
        "display", "camera", "sun", "team", "cup", "door", "suit", "dress", "software",
        "hand", "finger", "skin", "fur", "mammal", "wildlife", "furniture", "paper"
    )

    /** Only these labels can put a photo into Animals & Pets (generic ones like Fur/Mammal cannot). */
    private val strongAnimals = setOf(
        "dog", "cat", "bird", "animal", "pet", "horse", "fish", "cow", "puppy", "kitten",
        "insect", "butterfly", "reptile", "rabbit", "elephant", "lion", "tiger", "deer",
        "snake", "duck", "monkey", "bear"
    )

    private val receiptWords = setOf(
        "total", "invoice", "receipt", "amount", "tax", "gst", "subtotal", "cash",
        "balance", "qty", "bill", "paid", "payment", "vat", "change"
    )

    private val splitter = Regex("[^a-z0-9]+")

    private fun matches(label: String, words: Set<String>, keyword: String): Boolean =
        if (keyword.contains(' ')) label.contains(keyword)
        else words.contains(keyword) || words.contains(keyword + "s")

    class Result(val categories: List<String>, val reasons: List<String>)

    private const val STRONG_CONFIDENCE = 0.6f

    fun classify(
        labels: List<Pair<String, Float>>,
        ocrText: String,
        bucketName: String,
        displayName: String,
        faceCount: Int = 0
    ): List<String> = classifyDetailed(labels, ocrText, bucketName, displayName, faceCount).categories

    /**
     * Every category must be backed by evidence: a strong (non-generic) AI keyword at
     * 60% confidence or more, a detected face, OCR text, or the folder / file name.
     * Generic keywords (hand, skin, text, screen...) alone never create a category.
     */
    fun classifyDetailed(
        labels: List<Pair<String, Float>>,
        ocrText: String,
        bucketName: String,
        displayName: String,
        faceCount: Int = 0
    ): Result {
        val scores = HashMap<String, Float>()
        val strongConfidence = HashMap<String, Float>()
        val evidence = HashMap<String, MutableList<String>>()
        val signals = HashMap<String, MutableList<String>>()
        fun add(category: String, value: Float) {
            scores[category] = (scores[category] ?: 0f) + value
        }
        fun signal(category: String, text: String, value: Float) {
            add(category, value)
            signals.getOrPut(category) { mutableListOf() }.add(text)
        }

        // 1. AI keywords (ML Kit labels), best 8 only
        for ((label, confidence) in labels.sortedByDescending { it.second }.take(8)) {
            val lower = label.lowercase(Locale.ROOT)
            val words = lower.split(splitter).filter { it.isNotEmpty() }.toSet()
            for (rule in rules) {
                val strongKeyword = rule.keywords.firstOrNull {
                    it !in weakKeywords && matches(lower, words, it)
                }
                val keyword = strongKeyword ?: rule.keywords.firstOrNull { matches(lower, words, it) }
                    ?: continue
                val isStrong = strongKeyword != null
                add(rule.category, rule.weight * confidence * 2f * (if (isStrong) 1f else 0.4f))
                if (isStrong) {
                    strongConfidence[rule.category] =
                        maxOf(strongConfidence[rule.category] ?: 0f, confidence)
                }
                evidence.getOrPut(rule.category) { mutableListOf() }.add(label)
            }
        }

        // 2. Faces
        if (faceCount > 0) {
            signal(PEOPLE, "$faceCount face(s) detected", 5f + minOf(faceCount, 6) * 0.8f)
            if (faceCount >= 3) signal(GROUPS, "$faceCount faces in one photo", 4f)
        }

        // 3. Folder and file name hints
        val bucket = bucketName.lowercase(Locale.ROOT)
        val name = displayName.lowercase(Locale.ROOT)
        val screenshotContext = bucket.contains("screenshot") ||
            name.contains("screenshot") || name.contains("screen_shot") || name.contains("screen shot")
        if (screenshotContext) signal(SCREENSHOTS, "screenshot folder / file name", 4f)
        if (listOf("document", "scan", "receipt", "pdf", "invoice").any { bucket.contains(it) }) {
            signal(DOCUMENTS, "document-like folder name", 3f)
        }
        if (listOf("receipt", "invoice", "scan", "bill").any { name.contains(it) }) {
            signal(DOCUMENTS, "document-like file name", 3f)
        }
        if (bucket.contains("selfie") || name.contains("selfie") || name.contains("portrait")) {
            signal(PEOPLE, "selfie / portrait name", 3f)
        }

        // 4. OCR text
        val ocrWords = ocrText.lines().flatMap { it.split(' ') }.filter { it.isNotBlank() }
        val wordCount = ocrWords.size
        val receiptHits = ocrWords.count {
            it.lowercase(Locale.ROOT).trim(':', '.', ',', ';') in receiptWords
        }
        if (receiptHits >= 2) {
            signal(DOCUMENTS, "receipt words in text", 2.5f + minOf(receiptHits, 6) * 0.3f)
        }
        when {
            wordCount >= 60 -> {
                signal(DOCUMENTS, "$wordCount words of text", 3f)
                if (screenshotContext) signal(SCREENSHOTS, "text on screenshot", 2f)
            }
            wordCount >= 20 -> {
                if (screenshotContext) signal(SCREENSHOTS, "$wordCount words on screenshot", 2.5f)
                else signal(DOCUMENTS, "$wordCount words of text", 1.5f)
            }
            wordCount >= 8 && screenshotContext -> signal(SCREENSHOTS, "text on screenshot", 1f)
        }

        // Gate: a category needs real evidence, not just generic keywords.
        val allowed = scores.entries.filter { (category, value) ->
            value >= 1.2f &&
                ((strongConfidence[category] ?: 0f) >= STRONG_CONFIDENCE || signals.containsKey(category))
        }.sortedByDescending { it.value }

        if (allowed.isEmpty()) {
            return Result(listOf(UNCATEGORIZED), listOf("$UNCATEGORIZED: no confident keyword matched"))
        }
        val top = allowed.first().value
        val chosen = allowed
            .filterIndexed { index, e -> index == 0 || e.value >= maxOf(1.8f, top * 0.4f) }
            .take(3)
            .map { it.key }
        val reasons = chosen.map { category ->
            val parts = ArrayList<String>()
            evidence[category]?.distinct()?.let { if (it.isNotEmpty()) parts.add("keywords " + it.joinToString(", ")) }
            signals[category]?.distinct()?.let { parts.addAll(it) }
            "$category <- " + parts.joinToString("; ")
        }
        return Result(chosen, reasons)
    }
}
