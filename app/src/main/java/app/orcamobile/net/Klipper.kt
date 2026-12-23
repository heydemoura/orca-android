package app.orcamobile.net

/** A line of a printer's console: what was sent to it, what it said, or what it complained of. [time] in seconds since 1970. */
data class ConsoleLine(val text: String, val kind: Kind, val time: Double) {
    enum class Kind { Sent, Said, Error }
}

/**
 * A value a macro takes. [default]: what the macro goes by when it isn't given, as its author wrote it; null when the
 * macro doesn't say, and [reckoned] when it works the default out itself.
 */
data class MacroValue(val name: String, val default: String?, val reckoned: Boolean = false)

/** What a Klipper macro takes, read from its own text, and the command that runs it with values. */
internal object MacroText {
    private val NOTE = Regex("\\{#.*?#\\}", RegexOption.DOT_MATCHES_ALL)
    private val USE = Regex("(?<![\\w.])params(?:\\.([A-Za-z_]\\w*)|\\[\\s*['\"]([A-Za-z_]\\w*)['\"]\\s*\\])")
    /** The filters between a value and its default: "|int", "|float(2)". */
    private val FILTER = Regex("\\s*\\|\\s*(\\w+)\\s*")
    private val NUMBER = Regex("-?\\d+(\\.\\d*)?|-?\\.\\d+")

    /** In the order the macro first asks for them. */
    fun values(gcode: String): List<MacroValue> {
        val text = NOTE.replace(gcode, " ")
        val found = LinkedHashMap<String, MacroValue>()
        for (m in USE.findAll(text)) {
            // Klipper knows them in capitals only: anything else is one of the dictionary's own words ("params.items()")
            val name = m.groupValues[1].ifEmpty { m.groupValues[2] }
            if (name != name.uppercase()) continue
            val written = default(text, m.range.last + 1)
            val had = found[name]
            if (had == null || (had.default == null && !had.reckoned && written != null)) found[name] = when {
                written == null -> MacroValue(name, null)
                written.length >= 2 && written[0] in "'\"" && written.indexOf(written[0], 1) == written.length - 1 -> MacroValue(name, written.substring(1, written.length - 1))
                NUMBER.matches(written) || written.lowercase() in setOf("true", "false") -> MacroValue(name, written)
                else -> MacroValue(name, null, reckoned = true)
            }
        }
        return found.values.toList()
    }

    /** The first thing in the brackets of "|default(…)", which other filters may stand before; null without one. */
    private fun default(text: String, from: Int): String? {
        var at = from
        while (true) {
            val f = FILTER.matchAt(text, at) ?: return null
            at = f.range.last + 1
            val inside = if (at < text.length && text[at] == '(') brackets(text, at) ?: return null else null
            if (f.groupValues[1] == "default" || f.groupValues[1] == "d") return inside?.first?.trim()
            if (inside != null) at = inside.second
        }
    }

    /** What stands between the bracket at [open] and the comma or bracket that ends it, and where the text goes on after the closing one. */
    private fun brackets(text: String, open: Int): Pair<String, Int>? {
        var depth = 0; var quote = ' '; var comma = -1
        for (i in open until minOf(text.length, open + 2000)) {
            val c = text[i]
            when {
                quote != ' ' -> if (c == quote) quote = ' '
                c == '\'' || c == '"' -> quote = c
                c in "([{" -> depth++
                c in ")]}" -> if (--depth == 0) return text.substring(open + 1, if (comma > 0) comma else i) to i + 1
                c == ',' && depth == 1 && comma < 0 -> comma = i
            }
        }
        return null
    }

    /** Whether Klipper can be given [value]: it reads "#", ";" and "*" as the end of a command, and has no way to write a quote. */
    fun takes(value: String): Boolean = value.none { it in "#;*\"\\" || it.isISOControl() }

    /** The command that runs [macro] with [values]; one left empty is left out, for the macro's own default. */
    fun command(macro: String, values: Map<String, String>): String = buildString {
        append(macro)
        for ((name, given) in values) {
            val v = given.trim()
            if (v.isEmpty()) continue
            if (!takes(v)) throw PrintHostException("$name can't have any of these in it: # ; * \" \\")
            append(' ').append(name).append('=').append(if (v.any { it.isWhitespace() || it == '\'' }) "\"$v\"" else v)
        }
    }
}

/** A spool Spoolman looks after. [left] and [full] in grams, null when it wasn't told what the spool weighs. */
data class KeptSpool(val id: Int, val name: String, val vendor: String, val material: String, val color: Int?, val left: Double?, val full: Double?, val place: String) {
    val title: String get() = listOf(vendor, name).filter { it.isNotEmpty() }.joinToString(" ").ifEmpty { material.ifEmpty { "Spool $id" } }
}

/** Spoolman as the printer sees it: whether it answers the printer, and the spool its prints are counted against (null: none). */
class SpoolShelf(val connected: Boolean, val active: Int?)

/**
 * Which values a RepRapFirmware macro takes. It says so nowhere: it is read from how the macro uses them ("param.S").
 * They have single letters for names; P is the macro's file itself.
 */
internal object DuetMacro {
    private val USE = Regex("(?<![\\w.])param\\.([A-Z])(?!\\w)")
    private val QUOTED = Regex("\"[^\"\\n]*\"")
    /** The macro goes on without it. One that is only asked after ("if !exists(param.S)") may as well be a must. */
    private val SPARED = Regex("exists\\s*\\(\\s*param\\.([A-Z])\\s*\\)\\s*\\?")
    /** "{exists(param.S) ? param.S : 200}", the usual way to give one a default. */
    private val OTHERWISE = Regex("exists\\s*\\(\\s*param\\.([A-Z])\\s*\\)\\s*\\?\\s*param\\.\\1\\s*:\\s*(\"[^\"]*\"|[^\\s(){}\"]+)\\s*(?=[)}]|$)", RegexOption.MULTILINE)
    private val NUMBER = Regex("-?\\d+(\\.\\d*)?|-?\\.\\d+")

    /** In the order the macro first asks for them. */
    fun values(gcode: String): List<MacroValue> {
        val text = gcode.lines().joinToString("\n") { bare(it) }
        val given = OTHERWISE.findAll(text).map { it.groupValues[1] to it.groupValues[2] }
            .filter { (_, v) -> v.startsWith("\"") || NUMBER.matches(v) || v == "true" || v == "false" }.associate { (n, v) -> n to v.trim('"') }
        val spared = SPARED.findAll(text).map { it.groupValues[1] }.toSet()
        // what stands in quotes is text for people, not worked out
        return USE.findAll(QUOTED.replace(text, "\"\"")).map { it.groupValues[1] }.distinct().filter { it !in setOf("P", "G", "M", "N") }
            .map { MacroValue(it, given[it], reckoned = it !in given && it in spared) }.toList()
    }

    /** Without the comment at its end; a ";" in quotes begins none. */
    private fun bare(line: String): String {
        var quoted = false
        for ((i, c) in line.withIndex()) if (c == '"') quoted = !quoted else if (c == ';' && !quoted) return line.substring(0, i)
        return line
    }

    /** Numbers go as they are, yes and no as an expression, and all else in quotes. */
    fun written(value: String): String = when {
        NUMBER.matches(value) -> value
        value.lowercase() in setOf("true", "false") -> "{${value.lowercase()}}"
        else -> "\"${value.replace("\"", "\"\"").replace("'", "''")}\""
    }
}
