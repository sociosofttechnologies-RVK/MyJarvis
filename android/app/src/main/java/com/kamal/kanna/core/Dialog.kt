package com.kamal.kanna.core

/** Small helpers for talking in turns: knowing when you've finished, and reading yes / no. */
object Dialog {
    private val stopPhrases = listOf(
        "that's it", "that is it", "thats it", "that's all", "that is all", "thats all",
        "athu thaan", "adhu dhaan", "athu dhaan", "podhum", "pothum",
    )
    /** Said alone after a pause, these also end what you're saying. Inside a sentence "done" stays part of it. */
    private val stopAlone = setOf("done", "i'm done", "im done", "i am done", "finish", "over", "stop listening", "bas", "mudinjiduchu", "mudinjiruchu")

    /**
     * One stretch of speech → (what to keep, whether you said you're finished).
     * "Malari need to fix login that's it" → ("Malari need to fix login", true); "done" alone → ("", true).
     */
    fun split(segment: String): Pair<String, Boolean> {
        val t = TextUtil.normalize(segment)
        if (t in stopAlone) return "" to true
        if (t in stopPhrases) return "" to true
        val tail = Regex("[\\s,.]+(" + stopPhrases.joinToString("|") { it.replace("'", "['’]?") } + ")[\\s.!]*$", RegexOption.IGNORE_CASE)
        tail.find(segment)?.let { return segment.substring(0, it.range.first).trim().trimEnd(',', '.') to true }
        return segment.trim() to false
    }

    private val yes = setOf("yes", "yeah", "yep", "yup", "ok", "okay", "save", "save it", "yes save", "yes save it", "correct",
        "right", "sure", "confirm", "go ahead", "fine", "perfect", "aama", "aamam", "amam", "aam", "sari", "seri", "saree", "haan", "ha", "podu",
        "yes please", "ok save", "okay save", "that's right", "thats right", "that is right")
    private val no = setOf("no", "nope", "nah", "cancel", "don't", "dont", "don't save", "dont save", "do not save", "wrong", "not correct",
        "illa", "illai", "venda", "vendam", "nahi", "delete", "discard", "no no", "leave it", "forget it", "scrap that")

    /** true = yes, false = no, null = something else (treated as a correction). */
    fun answer(text: String): Boolean? {
        val t = TextUtil.normalize(text).removeSuffix(" thanks").removeSuffix(" thank you").trim()
        if (t in yes) return true
        if (t in no) return false
        val first = t.substringBefore(' ')
        if (t.split(' ').size <= 3 && first in setOf("yes", "yeah", "ok", "okay", "sari", "aama")) return true
        if (t.split(' ').size <= 3 && first in setOf("no", "cancel", "illa", "venda")) return false
        return null
    }
}
