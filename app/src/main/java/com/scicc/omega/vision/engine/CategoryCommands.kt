package com.scicc.omega.vision.engine

import java.util.Locale

sealed class CategoryCommand {
    data class MoveKeyword(val keywords: List<String>, val category: String) : CategoryCommand()
    data class MoveCategory(val from: String, val to: String) : CategoryCommand()
    data class MoveThis(val category: String) : CategoryCommand()
    object Reset : CategoryCommand()
    object ShowRules : CategoryCommand()
}

/** Understands category-editing requests in chat, fully offline. */
object CategoryCommands {
    private val fillers = setOf(
        "all", "the", "my", "every", "photos", "photo", "images", "image", "pictures", "picture",
        "pics", "pic", "of", "with", "having", "containing", "that", "are", "which", "have", "showing", "where"
    )
    private val thisWords = setOf("this", "it", "this image", "this photo", "this picture", "this pic")

    private val reset = Regex(
        "^(undo|reset|clear|remove) (all )?(my )?(category )?(changes|rules|corrections|customi[sz]ations)$"
    )
    private val show = Regex("^(show|list) (my )?(category )?(rules|changes|corrections)$")
    private val rename = Regex("^rename (?:the )?(?:category )?(.+?) (?:to|as) (.+)$", RegexOption.IGNORE_CASE)
    private val create = Regex(
        "^(?:create|make|add) (?:a |an )?(?:new )?category (?:called |named )?(.+?) (?:for|with|from|containing) (.+)$",
        RegexOption.IGNORE_CASE
    )
    private val move = Regex(
        "^(?:move|put|change|set|shift|file|categori[sz]e|classify|mark|label)\\s+(.+)\\s+(?:to|into|under|as|in)\\s+(.+)$",
        RegexOption.IGNORE_CASE
    )

    fun parse(text: String, existing: List<String>): CategoryCommand? {
        val t = text.trim().trim('.', '!', '?').replace(Regex("\\s+"), " ")
        if (t.isEmpty()) return null
        val lower = t.lowercase(Locale.ROOT)
        if (reset.matches(lower)) return CategoryCommand.Reset
        if (show.matches(lower)) return CategoryCommand.ShowRules

        rename.matchEntire(t)?.let { m ->
            val from = findExisting(clean(m.groupValues[1]), existing) ?: return@let
            val to = tidy(m.groupValues[2], existing)
            if (to.isNotEmpty() && !to.equals(from, true)) return CategoryCommand.MoveCategory(from, to)
        }
        create.matchEntire(t)?.let { m ->
            val kws = keywords(m.groupValues[2])
            val cat = tidy(m.groupValues[1], existing)
            if (kws.isNotEmpty() && cat.isNotEmpty()) return CategoryCommand.MoveKeyword(kws, cat)
        }
        move.matchEntire(t)?.let { m ->
            val srcRaw = m.groupValues[1].lowercase(Locale.ROOT).trim()
            val dest = tidy(m.groupValues[2], existing)
            if (dest.isEmpty()) return null
            if (srcRaw in thisWords) return CategoryCommand.MoveThis(dest)
            val src = srcRaw.removePrefix("category ").removePrefix("all ").removePrefix("the ").trim()
            findExisting(src.removeSuffix(" category"), existing)?.let { from ->
                if (!from.equals(dest, true)) return CategoryCommand.MoveCategory(from, dest)
            }
            val kws = keywords(srcRaw)
            if (kws.isNotEmpty()) return CategoryCommand.MoveKeyword(kws, dest)
        }
        return null
    }

    private fun findExisting(name: String, existing: List<String>): String? =
        existing.firstOrNull { it.equals(name.trim(), ignoreCase = true) }

    private fun clean(s: String): String = s.trim().trim('"', '\'')

    private fun keywords(source: String): List<String> =
        source.lowercase(Locale.ROOT)
            .split(",", " and ", " or ")
            .map { part ->
                part.trim().split(' ').filter { it.isNotEmpty() && it !in fillers }.joinToString(" ")
            }
            .filter { it.length >= 2 }
            .distinct()

    private fun tidy(raw: String, existing: List<String>): String {
        var s = clean(raw).replace(Regex("(?i)^(the )?(category|folder|album) "), "")
            .replace(Regex("(?i)^the "), "")
            .replace(Regex("(?i) (category|folder|album)$"), "")
            .trim()
        if (s.isEmpty()) return ""
        findExisting(s, existing)?.let { return it }
        s = s.split(' ').filter { it.isNotEmpty() }
            .joinToString(" ") { w -> w.replaceFirstChar { c -> c.uppercase() } }
        return s.take(40)
    }
}
