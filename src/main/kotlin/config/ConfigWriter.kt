package config

/** Writes a [Config] as text that `scas` accepts. The output is stable: parse(write(c)) == c. */
object ConfigWriter {

    fun write(config: Config, newline: String = "\r\n"): String {
        val out = StringBuilder()
        fun line(text: String = "", comment: String? = null) {
            out.append(text)
            if (comment != null) {
                if (text.isNotEmpty()) out.append("  ")
                out.append(if (comment.isEmpty()) "#" else "# $comment")
            }
            out.append(newline)
        }
        fun commentLines(list: List<String>, indent: String) = list.forEach {
            out.append(indent)
            line("", it)
        }
        fun command(c: MacroCommand, indent: String) {
            commentLines(c.comments, indent)
            line(indent + (listOf(c.name) + c.args.map(::quoteIfNeeded)).joinToString(" "), c.comment)
        }

        for (item in config.items) {
            commentLines(item.comments, "")
            when (item) {
                is Spacer -> if (item.blankLine) line()
                is Force -> line("force ${item.set.keyword}", item.comment)
                is Include -> line("include ${quoteIfNeeded(item.file)}", item.comment)
                is IfSelect -> line("ifselect ${item.select ?: "any"}", item.comment)
                is IfSet -> line("ifset " + item.sets.ifEmpty { null }?.joinToString(" ") { it.keyword }.orEmpty().ifEmpty { "any" }, item.comment)
                is IfKeyboard -> line("ifkeyboard ${item.keyboardId ?: "any"}", item.comment)
                is Unparsed -> line(item.text, item.comment)
                is RemapBlock -> {
                    line("remapblock", item.comment)
                    item.layer?.let { line("  layer $it") }
                    item.remaps.forEach {
                        commentLines(it.comments, "  ")
                        line("  ${it.from} ${it.to}", it.comment)
                    }
                    commentLines(item.trailingComments, "  ")
                    line("endblock")
                }
                is LayerBlock -> {
                    line("layerblock", item.comment)
                    item.entries.forEach {
                        commentLines(it.comments, "  ")
                        line("  " + (it.fnKeys + it.layer.toString()).joinToString(" "), it.comment)
                    }
                    commentLines(item.trailingComments, "  ")
                    line("endblock")
                }
                is MacroBlock -> {
                    line("macroblock", item.comment)
                    item.macros.forEach { m ->
                        commentLines(m.comments, "  ")
                        line("  " + (listOf("macro", m.trigger) + m.metas.map { it.toString() }).joinToString(" "), m.comment)
                        m.commands.forEach { command(it, "    ") }
                        if (m.onBreak != null) {
                            commentLines(m.onBreak.comments, "    ")
                            line("  onbreak" + if (m.onBreak.noRestoreMeta) " norestoremeta" else "", m.onBreak.comment)
                            m.onBreak.commands.forEach { command(it, "    ") }
                        }
                        commentLines(m.trailingComments, "    ")
                        line("  endmacro")
                    }
                    commentLines(item.trailingComments, "  ")
                    line("endblock")
                }
            }
        }
        return out.toString()
    }

    private fun quoteIfNeeded(s: String): String =
        if (s.isEmpty() || s.any { it.isWhitespace() || it == '#' }) "\"$s\"" else s
}
