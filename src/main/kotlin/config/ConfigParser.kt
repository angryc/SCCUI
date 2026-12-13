package config

/** A problem found while reading a config. [line] is 1-based. */
data class ParseIssue(val line: Int, val message: String)

data class ParseResult(val config: Config, val issues: List<ParseIssue>)

/**
 * Reads Soarer's Converter config text into a [Config].
 *
 * The parser never throws on bad input: it collects [ParseIssue]s and keeps going. Top-level lines it
 * does not understand are kept as [Unparsed] so that writing the config back loses nothing.
 */
object ConfigParser {

    fun parse(text: String): ParseResult = Parser(text).run()

    private class Line(val number: Int, val tokens: List<String>, val comment: String?, val raw: String) {
        val isBlank get() = tokens.isEmpty() && comment == null
        val isCommentOnly get() = tokens.isEmpty() && comment != null
        val keyword get() = tokens.firstOrNull()?.lowercase()
    }

    private class Parser(text: String) {
        private val lines = text.lines().mapIndexed { i, raw -> tokenize(i + 1, raw) }
        private var pos = 0
        private val issues = mutableListOf<ParseIssue>()
        private val items = mutableListOf<ConfigItem>()

        fun run(): ParseResult {
            // A trailing newline produces one empty last line; it is not a blank line of the config.
            val end = if (lines.isNotEmpty() && lines.last().isBlank) lines.size - 1 else lines.size
            val pendingComments = mutableListOf<String>()
            while (pos < end) {
                val line = lines[pos++]
                when {
                    line.isCommentOnly -> pendingComments += line.comment!!
                    line.isBlank -> {
                        items += Spacer(pendingComments.toList())
                        pendingComments.clear()
                    }
                    else -> {
                        items += parseItem(line, pendingComments.toList(), end)
                        pendingComments.clear()
                    }
                }
            }
            if (pendingComments.isNotEmpty()) {
                items += Spacer(pendingComments.toList(), blankLine = false)
            }
            return ParseResult(Config(items.toList()), issues.toList())
        }

        private fun issue(line: Line, message: String) {
            issues += ParseIssue(line.number, message)
        }

        private fun parseItem(line: Line, comments: List<String>, end: Int): ConfigItem {
            val args = line.tokens.drop(1)
            val unparsed = { message: String ->
                issue(line, message)
                Unparsed(line.raw.substringBefore('#').trim().ifEmpty { line.raw.trim() }, comments, line.comment)
            }
            return when (line.keyword) {
                "force" -> {
                    val set = args.singleOrNull()?.let { ScanSet.find(it) }
                    if (set == null) unparsed("force expects one of set1, set2, set3, set2ext")
                    else Force(set, comments, line.comment)
                }
                "include" -> {
                    if (args.size != 1) unparsed("include expects exactly one file name")
                    else Include(args[0], comments, line.comment)
                }
                "ifselect" -> {
                    val arg = args.singleOrNull()
                    when {
                        arg == null -> unparsed("ifselect expects a select number (0-7) or 'any'")
                        arg.equals("any", ignoreCase = true) -> IfSelect(null, comments, line.comment)
                        arg.toIntOrNull() in 0..7 -> IfSelect(arg.toInt(), comments, line.comment)
                        else -> unparsed("ifselect expects a select number (0-7) or 'any'")
                    }
                }
                "ifset" -> {
                    if (args.isEmpty()) return unparsed("ifset expects at least one of set1, set2, set3, set2ext, any")
                    if (args.any { it.equals("any", ignoreCase = true) }) {
                        IfSet(emptyList(), comments, line.comment)
                    } else {
                        val sets = args.map { ScanSet.find(it) }
                        if (sets.any { it == null }) unparsed("ifset expects set1, set2, set3, set2ext or any")
                        else IfSet(sets.filterNotNull(), comments, line.comment)
                    }
                }
                "ifkeyboard" -> {
                    val arg = args.singleOrNull()
                    when {
                        arg == null -> unparsed("ifkeyboard expects a hexadecimal keyboard ID or 'any'")
                        arg.equals("any", ignoreCase = true) -> IfKeyboard(null, comments, line.comment)
                        arg.matches(HEX) -> IfKeyboard(arg.uppercase(), comments, line.comment)
                        else -> unparsed("ifkeyboard expects a hexadecimal keyboard ID or 'any'")
                    }
                }
                "remapblock" -> parseRemapBlock(line, comments, end)
                "layerblock" -> parseLayerBlock(line, comments, end)
                "macroblock" -> parseMacroBlock(line, comments, end)
                else -> unparsed("Unknown command '${line.tokens.first()}'")
            }
        }

        /** Calls [body] for each line of a block until `endblock`, collecting comment lines in between. */
        private inline fun readBlock(start: Line, end: Int, body: (Line, List<String>) -> Unit): List<String> {
            val pendingComments = mutableListOf<String>()
            while (pos < end) {
                val line = lines[pos++]
                when {
                    line.isCommentOnly -> pendingComments += line.comment!!
                    line.isBlank -> {}
                    line.keyword == "endblock" -> return pendingComments.toList()
                    else -> {
                        body(line, pendingComments.toList())
                        pendingComments.clear()
                    }
                }
            }
            issue(start, "'${start.tokens.first()}' has no matching 'endblock'")
            return pendingComments.toList()
        }

        private fun parseRemapBlock(start: Line, comments: List<String>, end: Int): RemapBlock {
            var layer: Int? = null
            val remaps = mutableListOf<Remap>()
            val trailing = readBlock(start, end) { line, lineComments ->
                if (line.keyword == "layer") {
                    val n = line.tokens.getOrNull(1)?.toIntOrNull()
                    if (line.tokens.size != 2 || n == null || n !in 0..MAX_LAYER) {
                        issue(line, "layer expects a layer number (0-$MAX_LAYER)")
                    } else {
                        if (layer != null || remaps.isNotEmpty()) issue(line, "layer should be the first line of a remapblock")
                        layer = n
                    }
                } else if (line.tokens.size == 2) {
                    checkHid(line, line.tokens[0])
                    checkHid(line, line.tokens[1])
                    remaps += Remap(line.tokens[0].uppercase(), line.tokens[1].uppercase(), lineComments, line.comment)
                } else {
                    issue(line, "A remap needs exactly two codes: <from> <to>")
                }
            }
            return RemapBlock(layer, remaps, trailing, comments, start.comment)
        }

        private fun parseLayerBlock(start: Line, comments: List<String>, end: Int): LayerBlock {
            val entries = mutableListOf<LayerEntry>()
            val trailing = readBlock(start, end) { line, lineComments ->
                val layer = line.tokens.last().toIntOrNull()
                val keys = line.tokens.dropLast(1).map { it.uppercase() }
                when {
                    line.tokens.size < 2 || layer == null -> issue(line, "A layer entry needs function keys and a layer number")
                    layer !in 1..MAX_LAYER -> issue(line, "Layer number must be 1-$MAX_LAYER")
                    keys.any { it !in FN_KEYS } -> issue(line, "Only FN1 to FN8 can select a layer")
                    else -> entries += LayerEntry(keys, layer, lineComments, line.comment)
                }
            }
            return LayerBlock(entries, trailing, comments, start.comment)
        }

        private fun parseMacroBlock(start: Line, comments: List<String>, end: Int): MacroBlock {
            val macros = mutableListOf<Macro>()
            var current: Macro? = null
            var inOnBreak = false
            val pending = mutableListOf<String>()

            fun finishMacro(trailing: List<String>) {
                current?.let { macros += it.copy(trailingComments = trailing) }
                current = null
                inOnBreak = false
            }

            while (pos < end) {
                val line = lines[pos++]
                when {
                    line.isCommentOnly -> pending += line.comment!!
                    line.isBlank -> {}
                    line.keyword == "endblock" -> {
                        if (current != null) {
                            issue(line, "Macro '${current!!.trigger}' has no 'endmacro'")
                            finishMacro(pending.toList())
                            pending.clear()
                        }
                        return MacroBlock(macros, pending.toList(), comments, start.comment)
                    }
                    line.keyword == "macro" -> {
                        if (current != null) {
                            issue(line, "Macro '${current!!.trigger}' has no 'endmacro'")
                            finishMacro(emptyList())
                        }
                        val trigger = line.tokens.getOrNull(1)
                        if (trigger == null) {
                            issue(line, "macro expects a trigger key")
                        } else {
                            checkHid(line, trigger)
                            val metas = line.tokens.drop(2).mapNotNull { token ->
                                parseMeta(token).also { if (it == null) issue(line, "Unknown meta '$token'") }
                            }
                            current = Macro(trigger.uppercase(), metas, comments = pending.toList(), comment = line.comment)
                        }
                        pending.clear()
                    }
                    line.keyword == "endmacro" -> {
                        if (current == null) issue(line, "'endmacro' without 'macro'")
                        finishMacro(pending.toList())
                        pending.clear()
                    }
                    line.keyword == "onbreak" -> {
                        val macro = current
                        when {
                            macro == null -> issue(line, "'onbreak' outside a macro")
                            macro.onBreak != null -> issue(line, "A macro can only have one 'onbreak'")
                            else -> {
                                val extra = line.tokens.drop(1)
                                val noRestore = extra.any { it.equals("norestoremeta", ignoreCase = true) }
                                if (extra.any { !it.equals("norestoremeta", ignoreCase = true) }) {
                                    issue(line, "onbreak only accepts 'norestoremeta'")
                                }
                                current = macro.copy(
                                    onBreak = OnBreak(noRestore, comments = pending.toList(), comment = line.comment),
                                )
                                inOnBreak = true
                            }
                        }
                        pending.clear()
                    }
                    else -> {
                        val macro = current
                        if (macro == null) {
                            issue(line, "Command outside a macro: '${line.tokens.first()}'")
                        } else {
                            val command = MacroCommand(line.tokens[0].uppercase(), normalizeMetaArgs(line.tokens[0], line.tokens.drop(1)), pending.toList(), line.comment)
                            checkCommand(line, command)
                            current = if (inOnBreak) {
                                macro.copy(onBreak = macro.onBreak!!.copy(commands = macro.onBreak.commands + command))
                            } else {
                                macro.copy(commands = macro.commands + command)
                            }
                        }
                        pending.clear()
                    }
                }
            }
            issue(start, "'macroblock' has no matching 'endblock'")
            finishMacro(pending.toList())
            return MacroBlock(macros, emptyList(), comments, start.comment)
        }

        private fun checkHid(line: Line, name: String) {
            if (!HidCodes.isKnown(name)) issue(line, "Unknown key code '$name'")
        }

        private fun checkCommand(line: Line, command: MacroCommand) {
            val type = command.type
            if (type == null) {
                issue(line, "Unknown macro command '${command.name}'")
                return
            }
            val args = command.args
            when (type.argKind) {
                ArgKind.NONE -> if (args.isNotEmpty()) issue(line, "${type.name} takes no value")
                ArgKind.HID -> if (args.size != 1) issue(line, "${type.name} expects one key code") else checkHid(line, args[0])
                ArgKind.METAS -> when {
                    args.isEmpty() -> issue(line, "${type.name} expects one or more metas")
                    args.any { it.lowercase() !in META_ARGUMENT_NAMES && it.lowercase() !in META_ALIASES } ->
                        issue(line, "${type.name}: unknown meta in '${args.joinToString(" ")}'")
                }
                ArgKind.MILLISECONDS -> if (args.size != 1 || args[0].toIntOrNull()?.let { it in 0..MacroLimits.MAX_DELAY_MS } != true) {
                    issue(line, "${type.name} expects a delay of 0-${MacroLimits.MAX_DELAY_MS} milliseconds")
                }
                ArgKind.COMMAND -> if (args.isEmpty()) {
                    issue(line, "${type.name} must be combined with a command, e.g. PUSH_META CLEAR_META all")
                } else {
                    checkCommand(line, MacroCommand(args[0].uppercase(), args.drop(1)))
                }
            }
        }
    }

    const val MAX_LAYER = 8
    val FN_KEYS = (1..8).map { "FN$it" }

    private val HEX = Regex("[0-9A-Fa-f]{1,4}")
    private val META_ALIASES = setOf("lcontrol", "rcontrol", "control", "lwin", "rwin", "win")

    /** scdis prints "lcontrol" in CLEAR_META and the like, but scas only takes "lctrl" there. */
    private val META_ARGUMENT_FIXES = mapOf(
        "lcontrol" to "lctrl", "rcontrol" to "rctrl", "control" to "ctrl", "lwin" to "lgui", "rwin" to "rgui", "win" to "gui",
    )

    /** Rewrites meta aliases in a macro command's arguments (also after PUSH_META) to names scas accepts. */
    private fun normalizeMetaArgs(name: String, args: List<String>): List<String> {
        val type = MacroCommandType.entries.firstOrNull { it.name == name.uppercase() } ?: return args
        return when (type.argKind) {
            ArgKind.METAS -> args.map { META_ARGUMENT_FIXES[it.lowercase()] ?: it }
            ArgKind.COMMAND -> if (args.isEmpty()) args else listOf(args[0]) + normalizeMetaArgs(args[0], args.drop(1))
            else -> args
        }
    }

    fun parseMeta(token: String): MetaMatch? {
        var t = token.uppercase()
        val pressed = !t.startsWith("-")
        if (!pressed) t = t.substring(1)
        fun meta(name: String): Meta? = when (name) {
            "CTRL", "CONTROL" -> Meta.CTRL
            "SHIFT" -> Meta.SHIFT
            "ALT" -> Meta.ALT
            "GUI", "WIN" -> Meta.GUI
            else -> null
        }
        meta(t)?.let { return MetaMatch(it, Side.ANY, pressed) }
        val side = when (t.firstOrNull()) {
            'L' -> Side.LEFT
            'R' -> Side.RIGHT
            else -> return null
        }
        return meta(t.substring(1))?.let { MetaMatch(it, side, pressed) }
    }

    private fun tokenize(number: Int, raw: String): Line {
        val tokens = mutableListOf<String>()
        var comment: String? = null
        val current = StringBuilder()
        var inQuotes = false
        var hasToken = false
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            when {
                inQuotes && c == '"' -> inQuotes = false
                inQuotes -> current.append(c)
                c == '"' -> { inQuotes = true; hasToken = true }
                c == '#' -> { comment = raw.substring(i + 1).trim(); break }
                c.isWhitespace() -> if (hasToken) {
                    tokens += current.toString(); current.clear(); hasToken = false
                }
                else -> { current.append(c); hasToken = true }
            }
            i++
        }
        if (hasToken) tokens += current.toString()
        return Line(number, tokens, comment, raw)
    }
}
