package com.kamal.kanna.core

/** What the user asked for. The parser only reads words; Actions decides against the stored data. */
sealed interface Cmd {
    data object Stop : Cmd
    data object Undo : Cmd
    data class Brief(val kind: BriefKind?) : Cmd
    data class CreateProject(val name: String, val stream: String?, val priority: Priority?) : Cmd
    data class Park(val target: String, val park: Boolean) : Cmd
    data class Remind(val body: String, val myVoice: Boolean) : Cmd
    data class Snooze(val body: String) : Cmd
    data class SetPriority(val target: String, val priority: Priority) : Cmd
    data class SetStatus(val target: String, val status: Status) : Cmd
    data class Close(val target: String) : Cmd
    data class Ask(val target: String, val highOnly: Boolean) : Cmd
    data class Note(val rest: String) : Cmd
    data class Correct(val wrong: String, val right: String) : Cmd
    data class Log(val text: String) : Cmd
    data class SelfTalk(val rest: String) : Cmd
    /** Play your self talks (list = just say their names). rest holds the hints: a tag, a date, words from the title. */
    data class PlayTalk(val rest: String, val list: Boolean = false) : Cmd
    /** Play your slap clips (list = just say what you have). target: a project or stream, or empty. */
    data class PlaySlaps(val target: String, val list: Boolean = false) : Cmd
    /** Read out a project's (or stream's, or the Inbox's) entries. */
    data class Read(val target: String, val soft: Boolean = false) : Cmd  // soft: if nothing matches, it was an update
    data class RecordSlap(val target: String) : Cmd
    /** Go through projects and listen to their entries (list = name the projects first). */
    data class Browse(val target: String, val list: Boolean) : Cmd
    data class SetMode(val key: String, val value: String) : Cmd
    /** Needs the PC brain: learned | plan | now | why | teach | question */
    data class Brain(val kind: String, val text: String) : Cmd
}

object Parser {
    private const val DONE =
        "done|completed|complete|finished|resolved|closed|over|mudinjiduchu|mudinjiruchu|mudinjathu|mudinjidichu|mudinjachu|mudichitten|mudichiten"
    private const val PRIO = "high|top|urgent|important|medium|normal|low"

    fun priorityOf(w: String): Priority = when (w) {
        "high", "top", "urgent", "important" -> Priority.HIGH
        "low" -> Priority.LOW
        else -> Priority.MEDIUM
    }

    /** "all " when you asked for more than one ("talks", "all my talks"). */
    private fun many(t: String) = if (Regex("\\b(all|talks|journals|recordings)\\b").containsMatchIn(t)) "all " else ""

    private fun modes(t: String): Cmd? {
        Regex("^(?:start\\s+)?(?:self talk|self-talk|selftalk|talk to myself|let me talk to myself|talk to me)\\b(.*)$").find(t)?.let {
            return Cmd.SelfTalk(it.groupValues[1].trim())
        }
        // Self talks: "play my last talk", "play my work talks", "play talk about Malari", "list my talks", "how many talks"
        val talkWord = "(?:self[\\s-]?)?(?:talks?|journals?|journal entries|recordings?)"
        Regex("^(?:play|replay|read|hear)\\s+(?:back\\s+)?(?:me\\s+)?(?:all\\s+)?(?:of\\s+)?(?:my\\s+|the\\s+)?(?:last\\s+|latest\\s+)?(.*?)\\s*$talkWord\\b(.*)$").find(t)?.let {
            val pre = it.groupValues[1].trim()
            if (pre.split(' ').size <= 2 && !Regex("\\bslaps?\\b").containsMatchIn(pre)) return Cmd.PlayTalk(many(t) + "$pre ${it.groupValues[2]}".trim())
        }
        Regex("^(?:list|show|tell me|name)\\s+(?:me\\s+)?(?:all\\s+)?(?:my\\s+|the\\s+)?(.*?)\\s*$talkWord\\b(.*)$").find(t)?.let {
            return Cmd.PlayTalk(many(t) + "${it.groupValues[1]} ${it.groupValues[2]}".trim(), list = true)
        }
        Regex("^(?:what|which|how many)\\s+(.*?)\\s*$talkWord\\b(.*)$").find(t)?.let {
            return Cmd.PlayTalk("${it.groupValues[1]} ${it.groupValues[2]}".replace(Regex("\\b(do|did|have|i|my)\\b"), " ").replace(Regex("\\s+"), " ").trim(), list = true)
        }
        // Slap clips: "slap me", "play my slap", "play slap for Malari", "list my slaps", "what slaps do I have"
        if (Regex("^(?:slap me|slap me now|give me a slap|adi|oru adi)$").matches(t)) return Cmd.PlaySlaps("")
        Regex("^(?:play|replay|read|hear)\\s+(?:me\\s+)?(?:a\\s+|my\\s+|the\\s+)?(?:last\\s+|latest\\s+)?(all\\s+(?:my\\s+)?)?slaps?(?:\\s+clips?)?(?:\\s+(?:for|on|about)\\s+(.+))?$").find(t)?.let {
            val all = it.groupValues[1].isNotEmpty() || Regex("\\bslaps\\b").containsMatchIn(t)
            return Cmd.PlaySlaps((if (all) "all " else "") + it.groupValues[2].trim())
        }
        Regex("^(?:list|show|tell me)\\s+(?:me\\s+)?(?:all\\s+)?(?:my\\s+|the\\s+)?slaps?(?:\\s+clips?)?(?:\\s+(?:for|on)\\s+(.+))?$").find(t)?.let { return Cmd.PlaySlaps(it.groupValues[1].trim(), list = true) }
        if (Regex("^(?:what|which|how many)\\s+slaps?\\b").containsMatchIn(t)) return Cmd.PlaySlaps("", list = true)
        Regex("^(?:record|save|make)\\s+(?:a\\s+|my\\s+)?slap(?:\\s+message|\\s+clip)?(?:\\s+for\\s+(.+))?$").find(t)?.let {
            return Cmd.RecordSlap(it.groupValues[1].trim())
        }
        Regex("^(?:turn\\s+|switch\\s+)?slap(?:\\s+me)?(?:\\s+mode)?\\s+(on|off)$").find(t)?.let { return Cmd.SetMode("slap", it.groupValues[1]) }
        Regex("^(?:turn|switch)\\s+(on|off)\\s+slap(?:\\s+me)?(?:\\s+mode)?$").find(t)?.let { return Cmd.SetMode("slap", it.groupValues[1]) }
        Regex("^(?:make\\s+|set\\s+)?slap(?:\\s+me)?(?:\\s+level|\\s+intensity|\\s+mode)?(?:\\s+to)?\\s+(gentle|firm|hard|slap|strong|soft)$").find(t)?.let {
            val v = when (it.groupValues[1]) { "gentle", "soft" -> "gentle"; "firm" -> "firm"; else -> "slap" }
            return Cmd.SetMode("slapLevel", v)
        }
        Regex("^(?:turn\\s+|switch\\s+)?(?:quiet|silent)\\s+mode\\s+(on|off)$").find(t)?.let { return Cmd.SetMode("quiet", it.groupValues[1]) }
        Regex("^(?:turn|switch)\\s+(on|off)\\s+(?:quiet|silent)\\s+mode$").find(t)?.let { return Cmd.SetMode("quiet", it.groupValues[1]) }
        if (Regex("^(go quiet|go silent|quiet mode|silent mode|don't speak|dont speak|pesaadha|pesadhe)$").matches(t)) return Cmd.SetMode("quiet", "on")
        if (Regex("^(speak again|you can speak|talk again|quiet mode off|pesu)$").matches(t)) return Cmd.SetMode("quiet", "off")
        return null
    }

    private fun brain(t: String): Cmd.Brain? {
        if (Regex("\\b(what have you (learned|learnt|noticed)|what do you know about me|how do i work|what's my (work )?style)\\b").containsMatchIn(t))
            return Cmd.Brain("learned", t)
        if (Regex("^(plan my day|what's my plan|what is my plan|what's the plan|what is the plan|today's plan|plan for today|what should i do today|enna plan)").containsMatchIn(t))
            return Cmd.Brain("plan", t)
        if (Regex("^(what should i do (now|next|first)|what('s| is) next|what next|ippo enna (pannanum|pannalam)|enna pannanum)").containsMatchIn(t))
            return Cmd.Brain("now", t)
        Regex("^why (is|are|did you put|is the|are the)\\s+(.+)$").find(t)?.let { return Cmd.Brain("why", it.groupValues[2]) }
        Regex("^(remember that|keep in mind that|keep in mind|from now on|my rule is|note that i|i work best|i prefer|i like to work|i don't like)\\s*(.*)$").find(t)?.let {
            val body = if (it.groupValues[1].startsWith("i ")) t else it.groupValues[2]
            if (body.isNotBlank()) return Cmd.Brain("teach", body)
        }
        if (Regex("^(when did i|when was|when is|did i|have i|how many|who is|who was|what did i|which project|how is .+ going|how's .+ going|status of|tell me about)\\b").containsMatchIn(t))
            return Cmd.Brain("question", t)
        return null
    }

    /** "read Malari", "what's in Malari", "notes for Home Maintenance", "Malari updates", "read my inbox". */
    private fun read(t: String): Cmd.Read? {
        if (Regex("\\b(brief|briefing|wrap|wrap up|summary|recap|plan)\\b").containsMatchIn(t)) return null
        val kinds = "updates|notes|entries|logs|tasks|reminders|blockers|items|status"  // plurals: "note for Malari…" adds a note
        Regex("^(?:read|read out|read me|show|show me|list|play)\\s+(?:me\\s+)?(?:all\\s+)?(?:of\\s+)?(?:my\\s+|the\\s+)?(.+)$").find(t)?.let { return Cmd.Read(it.groupValues[1]) }
        Regex("^what(?:'s| is| are| all)?\\s+(?:there\\s+)?(?:in|on|under|inside)\\s+(?:my\\s+|the\\s+)?(.+?)(?:\\s+project)?$").find(t)?.let { return Cmd.Read(it.groupValues[1]) }
        Regex("^(?:latest\\s+|recent\\s+|last\\s+)?(?:$kinds)\\s+(?:for|on|in|of|under|from)\\s+(.+)$").find(t)?.let { return Cmd.Read(t) }
        Regex("^(.+?)\\s+(?:$kinds)$").find(t)?.let { if (TextUtil.tokens(t).size <= 5) return Cmd.Read(t, soft = true) }
        Regex("^(.+?)\\s+(?:la\\s+)?enna\\s+(?:irukku|iruku|aachu|status)$").find(t)?.let { return Cmd.Read(it.groupValues[1], soft = true) }
        return null
    }

    fun parse(raw: String): Cmd {
        val t = TextUtil.normalize(raw)
        if (t.isBlank()) return Cmd.Log("")

        if (Regex("^(stop|podhum|pothum|quiet|be quiet|shut up|enough|cancel|never ?mind|no|nope|nothing|no thanks|no thank you|illa|onnum illa|onnumilla|that's all|that's it|thats it|that is all|good night|bye)$").matches(t)) return Cmd.Stop
        if (Regex("^(undo|undo that|cancel that|delete that|remove that|scratch that|venam|vendam)$").matches(t)) return Cmd.Undo

        modes(t)?.let { return it }
        BrowseParser.parse(t)?.let { return Cmd.Browse(it.target, it.list) }
        read(t)?.let { return it }
        brain(t)?.let { return it }

        Regex("^not\\s+(.+?)\\s+(?:it's\\s+|its\\s+|it is\\s+)?(.+)$").find(t)?.let {
            if (TextUtil.tokens(t).size <= 6) return Cmd.Correct(it.groupValues[1], it.groupValues[2])
        }

        if (TextUtil.tokens(t).size <= 7 && Regex("\\b(brief|briefing|wrap|wrap up|wrapup|summary|recap)\\b").containsMatchIn(t) &&
            !t.startsWith("remind")) {
            val kind = when {
                Regex("\\b(morning|day|today)\\b").containsMatchIn(t) -> BriefKind.MORNING
                Regex("\\b(evening|night|wrap)\\b").containsMatchIn(t) -> BriefKind.EVENING
                else -> null
            }
            return Cmd.Brief(kind)
        }

        Regex("^(?:please\\s+)?(?:create|add|start|make|open|new)\\s+(?:a\\s+)?(?:new\\s+)?project\\s+(?:called\\s+|named\\s+)?(.+?)(?:\\s+(?:under|in|into)\\s+(?:the\\s+|my\\s+)?(.+?)(?:\\s+stream)?)?(?:\\s+(?:with\\s+|as\\s+)?($PRIO)(?:\\s+priority)?)?$")
            .find(t)?.let { m ->
                return Cmd.CreateProject(
                    TextUtil.titleCase(m.groupValues[1]),
                    m.groupValues[2].ifBlank { null }?.let { TextUtil.titleCase(it) },
                    m.groupValues[3].ifBlank { null }?.let { priorityOf(it) },
                )
            }
        Regex("^new project\\s+(.+)$").find(t)?.let { return Cmd.CreateProject(TextUtil.titleCase(it.groupValues[1]), null, null) }

        Regex("^(un)?park\\s+(?:the\\s+)?(.+?)(?:\\s+project)?$").find(t)?.let {
            return Cmd.Park(it.groupValues[2], it.groupValues[1].isEmpty())
        }

        if (Regex("^(?:snooze|remind me again|later)\\b").containsMatchIn(t)) return Cmd.Snooze(t)
        if (Regex("\\b(remind|reminder|ninaivu|nyabagam|gnabagam)\\b").containsMatchIn(t)) {
            val voice = Regex("\\b(?:in|with|using)\\s+my\\s+(?:own\\s+)?voice\\b|\\bmy\\s+(?:own\\s+)?voice\\b|\\ben\\s+kural\\b|\\ben voice la\\b")
            val myVoice = voice.containsMatchIn(t)
            var body = voice.replace(t, " ")
            body = body.replace(Regex("\\b(please|can you|could you|set a reminder|set reminder|add a reminder|create a reminder|remind me|reminder|remind|ninaivu paduthu|nyabagam paduthu|gnabagam paduthu)\\b"), " ")
            return Cmd.Remind(body.replace(Regex("\\s+"), " ").trim(), myVoice)
        }

        if (Regex("\\b(pending|what's open|what is open|open items|enna irukku|what do i have|what are my tasks|my tasks|what's left|what is left|what's high priority|what is high priority)\\b").containsMatchIn(t)) {
            val high = Regex("\\b(high priority|urgent|important)\\b").containsMatchIn(t)
            return Cmd.Ask(t, high)
        }

        Regex("^(?:make|set|mark|change|move)\\s+(.+?)\\s+(?:to\\s+|as\\s+)?($PRIO)(?:\\s+priority)?$").find(t)?.let {
            return Cmd.SetPriority(it.groupValues[1], priorityOf(it.groupValues[2]))
        }
        Regex("^(.+?)\\s+(?:is\\s+)?(?:a\\s+)?($PRIO)\\s+priority$").find(t)?.let {
            return Cmd.SetPriority(it.groupValues[1], priorityOf(it.groupValues[2]))
        }
        Regex("^(.+?)\\s+(?:is\\s+)?(urgent)$").find(t)?.let { return Cmd.SetPriority(it.groupValues[1], Priority.HIGH) }

        Regex("^(?:mark\\s+|set\\s+)?(.+?)\\s+(?:is\\s+|as\\s+)?(at risk|on track|off track|blocked)$").find(t)?.let {
            val s = when (it.groupValues[2]) { "on track" -> Status.ON_TRACK; "blocked" -> Status.BLOCKED; else -> Status.AT_RISK }
            return Cmd.SetStatus(it.groupValues[1], s)
        }

        Regex("^(?:mark\\s+|close\\s+)?(.+?)\\s+(?:is\\s+|as\\s+)?($DONE)$").find(t)?.let { return Cmd.Close(it.groupValues[1]) }
        Regex("^(?:close|finish|complete|tick off)\\s+(.+)$").find(t)?.let { return Cmd.Close(it.groupValues[1]) }

        Regex("^(?:add\\s+a\\s+|make\\s+a\\s+|take\\s+a\\s+|save\\s+a\\s+)?note\\s+(?:for\\s+|on\\s+|to\\s+|in\\s+|about\\s+)?(.+)$").find(t)?.let {
            return Cmd.Note(it.groupValues[1])
        }

        return Cmd.Log(t)
    }
}
