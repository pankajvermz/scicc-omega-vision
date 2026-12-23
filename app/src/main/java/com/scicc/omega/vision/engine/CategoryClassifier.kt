package com.scicc.omega.vision.engine

import java.util.Locale

/**
 * Offline classifier. Every photo gets exactly ONE category, backed by real evidence.
 * Specific categories (Dogs, Cars, Flowers...) are produced when a strong subject label exists;
 * CategoryOrganizer later folds categories with too few photos into their parent or Uncategorized.
 */
object CategoryClassifier {
    const val DOCUMENTS = "Documents"
    const val RECEIPTS = "Receipts & Bills"
    const val SCREENSHOTS = "Screenshots"
    const val PEOPLE = "Selfies & Portraits"
    const val GROUPS = "Group Photos"
    const val NATURE = "Nature & Outdoors"
    const val FOOD = "Food & Drink"
    const val VEHICLES = "Vehicles & Transport"
    const val TECH = "Tech & Gadgets"
    const val ANIMALS = "Animals & Pets"
    const val PLACES = "Places & Buildings"
    const val UNCATEGORIZED = "Uncategorized"

    private class Rule(val category: String, val weight: Float, val keywords: Set<String>)

    private val rules = listOf(
        Rule(DOCUMENTS, 1.2f, setOf("document", "paper", "handwriting", "font", "text", "letter", "form",
            "certificate", "newspaper", "magazine", "poster", "whiteboard", "book", "notebook", "menu")),
        Rule(RECEIPTS, 1.3f, setOf("receipt", "invoice", "bill", "ticket")),
        Rule(SCREENSHOTS, 1.2f, setOf("screenshot", "user interface", "web page", "website", "web browser",
            "icon", "software", "multimedia")),
        Rule(PEOPLE, 1.0f, setOf("person", "people", "face", "selfie", "smile", "portrait", "man", "woman",
            "boy", "girl", "child", "baby", "crowd", "hair", "beard", "human", "skin", "eyebrow", "forehead",
            "cheek", "lip", "wedding", "bride", "fashion", "dress", "suit", "toddler", "friendship", "team",
            "hand", "finger")),
        Rule(NATURE, 1.0f, setOf("sky", "cloud", "mountain", "tree", "flower", "plant", "forest", "lake",
            "river", "sea", "beach", "ocean", "sunset", "sunrise", "grass", "landscape", "garden", "leaf",
            "waterfall", "snow", "sand", "field", "hill", "rock", "nature", "sunlight", "horizon", "wave",
            "petal", "sun", "moon", "valley")),
        Rule(FOOD, 1.1f, setOf("food", "dish", "meal", "cuisine", "drink", "beverage", "coffee", "tea", "fruit",
            "vegetable", "pizza", "cake", "dessert", "bread", "breakfast", "lunch", "dinner", "salad", "burger",
            "snack", "chocolate", "cooking", "recipe", "ingredient", "juice", "wine", "beer", "cocktail",
            "tableware", "plate", "bowl", "cup")),
        Rule(VEHICLES, 1.1f, setOf("car", "vehicle", "truck", "bus", "motorcycle", "bicycle", "bike", "train",
            "airplane", "aircraft", "boat", "ship", "wheel", "tire", "road", "taxi", "automotive", "scooter",
            "helicopter", "transport", "motor vehicle", "auto part", "van", "jeep")),
        Rule(TECH, 1.0f, setOf("computer", "laptop", "monitor", "television", "phone", "mobile phone",
            "electronics", "gadget", "keyboard", "display", "tablet", "screen", "circuit", "technology",
            "camera", "headphones", "console", "cable", "robot")),
        Rule(ANIMALS, 1.2f, setOf("dog", "cat", "bird", "animal", "pet", "horse", "fish", "cow", "puppy",
            "kitten", "wildlife", "insect", "butterfly", "reptile", "rabbit", "elephant", "lion", "tiger",
            "deer", "mammal", "fur", "snake", "duck", "monkey", "bear")),
        Rule(PLACES, 1.0f, setOf("building", "architecture", "city", "house", "tower", "bridge", "skyscraper",
            "church", "temple", "street", "monument", "landmark", "castle", "facade", "window", "urban", "room",
            "interior", "apartment", "hotel", "mosque", "palace", "town", "skyline", "door", "furniture"))
    )

    private val weakKeywords = setOf(
        "text", "font", "screen", "icon", "room", "window", "sky", "road", "form", "display", "camera",
        "sun", "team", "cup", "door", "suit", "dress", "software", "hand", "finger", "skin", "fur",
        "mammal", "wildlife", "furniture", "paper", "multimedia", "ticket", "bill"
    )

    /** Only these labels can put a photo into Animals & Pets. */
    private val strongAnimals = setOf(
        "dog", "cat", "bird", "animal", "pet", "horse", "fish", "cow", "puppy", "kitten", "insect",
        "butterfly", "reptile", "rabbit", "elephant", "lion", "tiger", "deer", "snake", "duck", "monkey", "bear"
    )

    private val minConfidence = mapOf(ANIMALS to 0.7f, VEHICLES to 0.7f)
    private const val DEFAULT_CONFIDENCE = 0.6f

    // --- specific (dynamic) categories -------------------------------------------------------
    private val specific = HashMap<String, Pair<String, String>>() // keyword -> (name, parent)
    private val parents = HashMap<String, String>() // name -> parent

    private fun spec(parent: String, name: String, vararg words: String) {
        parents[name] = parent
        words.forEach { specific[it] = name to parent }
    }

    init {
        spec(ANIMALS, "Dogs", "dog", "puppy")
        spec(ANIMALS, "Cats", "cat", "kitten")
        spec(ANIMALS, "Birds", "bird", "duck")
        spec(ANIMALS, "Horses", "horse")
        spec(ANIMALS, "Fish", "fish")
        spec(ANIMALS, "Insects", "insect", "butterfly")
        spec(VEHICLES, "Cars", "car", "taxi", "jeep", "van", "automotive", "motor vehicle", "auto part")
        spec(VEHICLES, "Bikes & Motorcycles", "motorcycle", "bicycle", "bike", "scooter")
        spec(VEHICLES, "Trains & Planes", "train", "airplane", "aircraft", "helicopter")
        spec(VEHICLES, "Boats", "boat", "ship")
        spec(NATURE, "Flowers", "flower", "petal")
        spec(NATURE, "Beach & Sea", "beach", "sea", "ocean", "wave", "sand")
        spec(NATURE, "Mountains & Snow", "mountain", "hill", "valley", "snow")
        spec(NATURE, "Sunsets", "sunset", "sunrise")
        spec(NATURE, "Trees & Gardens", "tree", "garden", "forest", "grass", "leaf")
        spec(FOOD, "Desserts & Sweets", "cake", "dessert", "chocolate")
        spec(FOOD, "Drinks", "coffee", "tea", "drink", "beverage", "juice", "wine", "beer", "cocktail")
        spec(FOOD, "Meals", "pizza", "burger", "salad", "breakfast", "lunch", "dinner", "meal")
        spec(PLACES, "Buildings & Landmarks", "building", "architecture", "skyscraper", "tower", "castle",
            "church", "temple", "mosque", "palace", "monument", "landmark")
        spec(PLACES, "Interiors", "interior", "apartment", "hotel")
        spec(TECH, "Computers", "computer", "laptop", "keyboard", "monitor")
        spec(TECH, "Phones & Tablets", "phone", "mobile phone", "tablet", "headphones")
    }

    /** Parent broad category of a specific one (e.g. Dogs -> Animals & Pets), or null. */
    fun parentOf(category: String): String? = parents[category]

    private val receiptWords = setOf(
        "total", "invoice", "receipt", "amount", "tax", "gst", "subtotal", "cash",
        "balance", "qty", "bill", "paid", "payment", "vat", "change"
    )

    private val splitter = Regex("[^a-z0-9]+")

    private fun matches(label: String, words: Set<String>, keyword: String): Boolean =
        if (keyword.contains(' ')) label.contains(keyword)
        else words.contains(keyword) || words.contains(keyword + "s")

    class Result(val categories: List<String>, val reasons: List<String>)

    fun classify(
        labels: List<Pair<String, Float>>,
        ocrText: String,
        bucketName: String,
        displayName: String,
        faceCount: Int = 0
    ): List<String> = classifyDetailed(labels, ocrText, bucketName, displayName, faceCount).categories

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

        val sorted = labels.sortedByDescending { it.second }.take(8)
        for ((label, confidence) in sorted) {
            val lower = label.lowercase(Locale.ROOT)
            val words = lower.split(splitter).filter { it.isNotEmpty() }.toSet()
            for (rule in rules) {
                val strongKeyword = rule.keywords.firstOrNull {
                    it !in weakKeywords && matches(lower, words, it) &&
                        (rule.category != ANIMALS || it in strongAnimals)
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

        // Faces: 3+ faces = group photo, 1-2 faces = selfie / portrait. People always beat animals/vehicles.
        if (faceCount >= 3) {
            signal(GROUPS, "$faceCount faces in one photo", 8f + minOf(faceCount, 8) * 0.5f)
        } else if (faceCount > 0) {
            signal(PEOPLE, "$faceCount face(s) detected", 5f + faceCount * 0.8f)
        }

        val bucket = bucketName.lowercase(Locale.ROOT)
        val name = displayName.lowercase(Locale.ROOT)
        val screenshotContext = bucket.contains("screenshot") ||
            name.contains("screenshot") || name.contains("screen_shot") || name.contains("screen shot")
        if (screenshotContext) signal(SCREENSHOTS, "screenshot folder / file name", 5f)
        if (listOf("document", "scan", "pdf").any { bucket.contains(it) }) {
            signal(DOCUMENTS, "document-like folder name", 3f)
        }
        if (listOf("receipt", "invoice", "bill").any { bucket.contains(it) || name.contains(it) }) {
            signal(RECEIPTS, "receipt-like folder / file name", 3.5f)
        }
        if (name.contains("scan")) signal(DOCUMENTS, "scan file name", 2.5f)
        if (bucket.contains("selfie") || name.contains("selfie") || name.contains("portrait")) {
            signal(PEOPLE, "selfie / portrait name", 3f)
        }

        val ocrWords = ocrText.lines().flatMap { it.split(' ') }.filter { it.isNotBlank() }
        val wordCount = ocrWords.size
        val receiptHits = ocrWords.count {
            it.lowercase(Locale.ROOT).trim(':', '.', ',', ';') in receiptWords
        }
        if (receiptHits >= 2 && !screenshotContext) {
            signal(RECEIPTS, "receipt words in text", 4f + minOf(receiptHits, 6) * 0.3f)
        }
        when {
            wordCount >= 60 -> {
                if (screenshotContext) signal(SCREENSHOTS, "text on screenshot", 2f)
                else signal(DOCUMENTS, "$wordCount words of text", 3f)
            }
            wordCount >= 20 -> {
                if (screenshotContext) signal(SCREENSHOTS, "$wordCount words on screenshot", 2.5f)
                else signal(DOCUMENTS, "$wordCount words of text", 1.5f)
            }
        }

        // Gate: real evidence needed. Animals / vehicles need higher confidence, and lose to faces.
        val allowed = scores.entries.filter { (category, value) ->
            val need = minConfidence[category] ?: DEFAULT_CONFIDENCE
            var ok = value >= 1.2f &&
                ((strongConfidence[category] ?: 0f) >= need || signals.containsKey(category))
            if (ok && faceCount > 0 && (category == ANIMALS || category == VEHICLES)) {
                ok = (strongConfidence[category] ?: 0f) >= 0.9f
            }
            ok
        }.sortedByDescending { it.value }

        if (allowed.isEmpty()) {
            return Result(listOf(UNCATEGORIZED), listOf("$UNCATEGORIZED: no confident evidence"))
        }
        val primary = allowed.first().key

        // Refine into a specific category when a strong subject label exists.
        var finalName = primary
        for ((label, confidence) in sorted) {
            if (confidence < 0.6f) continue
            val lower = label.lowercase(Locale.ROOT)
            val words = lower.split(splitter).filter { it.isNotEmpty() }.toSet()
            val hit = specific.entries.firstOrNull { (k, v) -> v.second == primary && matches(lower, words, k) }
            if (hit != null) {
                finalName = hit.value.first
                break
            }
        }

        val parts = ArrayList<String>()
        evidence[primary]?.distinct()?.let { if (it.isNotEmpty()) parts.add("keywords " + it.joinToString(", ")) }
        signals[primary]?.distinct()?.let { parts.addAll(it) }
        return Result(listOf(finalName), listOf("$finalName <- " + parts.joinToString("; ")))
    }
}
