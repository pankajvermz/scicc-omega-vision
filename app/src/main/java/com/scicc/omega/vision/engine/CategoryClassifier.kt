package com.scicc.omega.vision.engine

import java.util.Locale

/** Weighted keyword + folder + OCR word-count classifier. Fully offline. */
object CategoryClassifier {
    const val DOCUMENTS = "Documents & Receipts"
    const val SCREENSHOTS = "Screenshots & Docs"
    const val PEOPLE = "People & Portraits"
    const val NATURE = "Nature & Outdoors"
    const val FOOD = "Food & Drink"
    const val VEHICLES = "Vehicles & Transport"
    const val TECH = "Tech & Screens"
    const val ANIMALS = "Animals & Pets"
    const val PLACES = "Places & Buildings"
    const val UNCATEGORIZED = "Uncategorized"

    val ALL = listOf(
        DOCUMENTS, SCREENSHOTS, PEOPLE, NATURE, FOOD,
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
                "dress", "suit", "toddler", "friendship", "team"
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
        "display", "camera", "sun", "team", "cup", "door", "suit", "dress", "software"
    )

    private val receiptWords = setOf(
        "total", "invoice", "receipt", "amount", "tax", "gst", "subtotal", "cash",
        "balance", "qty", "bill", "paid", "payment", "vat", "change"
    )

    private val splitter = Regex("[^a-z0-9]+")

    private fun matches(label: String, words: Set<String>, keyword: String): Boolean =
        if (keyword.contains(' ')) label.contains(keyword)
        else words.contains(keyword) || words.contains(keyword + "s")

    /**
     * @param labels ML Kit labels as (text, confidence 0..1)
     */
    fun classify(
        labels: List<Pair<String, Float>>,
        ocrText: String,
        bucketName: String,
        displayName: String
    ): String {
        val scores = HashMap<String, Float>()
        fun add(category: String, value: Float) {
            scores[category] = (scores[category] ?: 0f) + value
        }

        // 1. ML Kit labels
        for ((label, confidence) in labels) {
            val lower = label.lowercase(Locale.ROOT)
            val words = lower.split(splitter).filter { it.isNotEmpty() }.toSet()
            for (rule in rules) {
                for (keyword in rule.keywords) {
                    if (matches(lower, words, keyword)) {
                        val strength = if (keyword in weakKeywords) 0.5f else 1f
                        add(rule.category, rule.weight * confidence * 2f * strength)
                    }
                }
            }
        }

        // 2. Folder and file name hints
        val bucket = bucketName.lowercase(Locale.ROOT)
        val name = displayName.lowercase(Locale.ROOT)
        val screenshotContext = bucket.contains("screenshot") ||
            name.contains("screenshot") || name.contains("screen_shot") || name.contains("screen shot")
        if (screenshotContext) add(SCREENSHOTS, 4f)
        if (listOf("document", "scan", "receipt", "pdf", "invoice").any { bucket.contains(it) }) add(DOCUMENTS, 3f)
        if (listOf("receipt", "invoice", "scan", "bill").any { name.contains(it) }) add(DOCUMENTS, 3f)
        if (bucket.contains("selfie") || name.contains("selfie") || name.contains("portrait")) add(PEOPLE, 3f)

        // 3. OCR word count and receipt vocabulary
        val ocrWords = ocrText.lines().flatMap { it.split(' ') }.filter { it.isNotBlank() }
        val wordCount = ocrWords.size
        val receiptHits = ocrWords.count {
            it.lowercase(Locale.ROOT).trim(':', '.', ',', ';') in receiptWords
        }
        if (receiptHits >= 2) add(DOCUMENTS, 2.5f + minOf(receiptHits, 6) * 0.3f)
        when {
            wordCount >= 60 -> {
                add(DOCUMENTS, 3f)
                if (screenshotContext) add(SCREENSHOTS, 2f)
            }
            wordCount >= 20 -> {
                if (screenshotContext) add(SCREENSHOTS, 2.5f) else add(DOCUMENTS, 1.5f)
            }
            wordCount >= 8 && screenshotContext -> add(SCREENSHOTS, 1f)
        }

        val best = scores.entries.maxByOrNull { it.value } ?: return UNCATEGORIZED
        return if (best.value < 1.2f) UNCATEGORIZED else best.key
    }
}
