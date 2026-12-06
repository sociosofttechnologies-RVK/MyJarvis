package com.kamal.kanna.core

import java.util.Locale

object TextUtil {
    /** A few Tamil-script words mapped to the English keywords the parser understands. */
    private val tamilScript = listOf(
        "நாளை மறுநாள்" to "day after tomorrow",
        "நாளைக்கு" to "tomorrow", "நாளை" to "tomorrow",
        "இன்னைக்கு" to "today", "இன்று" to "today",
        "முடிஞ்சிருச்சு" to "done", "முடிஞ்சது" to "done", "முடிந்தது" to "done",
        "நினைவூட்டு" to "remind me", "ஞாபகப்படுத்து" to "remind me",
        "போதும்" to "stop",
    )

    fun normalize(input: String): String {
        var t = input.lowercase(Locale.ROOT)
        for ((k, v) in tamilScript) t = t.replace(k, " $v ")
        t = t.replace("a.m.", "am").replace("p.m.", "pm").replace("a. m.", "am").replace("p. m.", "pm")
        t = t.replace("’", "'")
        t = t.replace(Regex("[,;!?\"“”—–:()]"), " ")
        t = t.replace(Regex("\\s-+\\s"), " ")
        // remove full stops but keep times like 6.30
        t = t.replace(Regex("\\.(?!\\d)"), " ")
        return t.replace(Regex("\\s+"), " ").trim()
    }

    fun tokens(s: String): List<String> = s.split(' ').filter { it.isNotBlank() }

    private val stop = setOf(
        "the", "a", "an", "to", "for", "on", "in", "of", "and", "is", "are", "task", "reminder",
        "blocker", "my", "me", "it", "that", "this", "with", "at", "la", "ah", "oda", "ku", "project",
        "please", "mark", "as", "be", "was", "has", "have", "about",
    )

    fun significant(s: String): List<String> = tokens(s).filter { it !in stop && it.length > 1 }

    fun lev(a: String, b: String): Int {
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..b.length) {
                val tmp = dp[j]
                dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                prev = tmp
            }
        }
        return dp[b.length]
    }

    /** True when a spoken token is close enough to a known word (handles mishearing and Tamil suffixes like "malarila"). */
    fun similar(spoken: String, known: String): Boolean {
        if (spoken == known) return true
        if (known.length >= 4 && spoken.startsWith(known) && spoken.length - known.length <= 3) return true
        val allow = when { known.length <= 3 -> 0; known.length <= 6 -> 1; else -> 2 }
        return lev(spoken, known) <= allow
    }

    fun titleCase(s: String): String =
        tokens(s).joinToString(" ") { w -> w.replaceFirstChar { it.titlecase(Locale.ROOT) } }

    /** Fraction of the target's significant words found (fuzzily) in the candidate. */
    fun overlap(target: List<String>, candidate: List<String>): Double {
        if (target.isEmpty() || candidate.isEmpty()) return 0.0
        val hits = target.count { t -> candidate.any { c -> similar(t, c) || similar(c, t) } }
        return hits.toDouble() / maxOf(1, minOf(target.size, candidate.size))
    }
}

data class ProjectMatch(val project: Project, val start: Int, val end: Int) // token span [start, end)

object Matcher {
    /** Finds the best project mentioned anywhere in the text. Longest name wins. */
    fun findProject(tokens: List<String>, projects: List<Project>): ProjectMatch? {
        var best: ProjectMatch? = null
        for (p in projects) {
            val name = TextUtil.tokens(TextUtil.normalize(p.name))
            if (name.isEmpty() || name.size > tokens.size) continue
            for (i in 0..tokens.size - name.size) {
                val ok = name.indices.all { k -> TextUtil.similar(tokens[i + k], name[k]) }
                if (ok) {
                    val m = ProjectMatch(p, i, i + name.size)
                    if (best == null || name.size > best.end - best.start) best = m
                    break
                }
            }
        }
        return best
    }

    fun withoutSpan(tokens: List<String>, m: ProjectMatch?): List<String> =
        if (m == null) tokens else tokens.subList(0, m.start) + tokens.subList(m.end, tokens.size)
}
