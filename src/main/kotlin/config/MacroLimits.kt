package config

/**
 * Size limits of macros in the converter's binary format, measured with scas v1.10:
 *
 * - A macro takes 5 bytes (trigger, 2 meta bytes, make count, break count + flag) plus 2 bytes per command.
 * - The make and the onbreak section each hold at most [MAX_COMMANDS] commands ("macro too long").
 * - A block takes 3 bytes (length, type, count) plus its macros, and its length is stored in one byte,
 *   so a block is at most [MAX_BLOCK_BYTES] bytes ("block too large").
 */
object MacroLimits {
    const val MAX_COMMANDS = 63
    const val MAX_BLOCK_BYTES = 255
    const val MAX_DELAY_MS = 255
    private const val BLOCK_HEADER_BYTES = 3
    private const val MACRO_HEADER_BYTES = 5
    private const val COMMAND_BYTES = 2

    fun macroBytes(macro: Macro): Int =
        MACRO_HEADER_BYTES + COMMAND_BYTES * (macro.commands.size + (macro.onBreak?.commands?.size ?: 0))

    fun blockBytes(macros: List<Macro>): Int = BLOCK_HEADER_BYTES + macros.sumOf(::macroBytes)

    /** True if the macro fits in a block on its own. */
    fun fitsInBlock(macro: Macro): Boolean = BLOCK_HEADER_BYTES + macroBytes(macro) <= MAX_BLOCK_BYTES

    /**
     * Splits [macros] into consecutive groups that each fit in one macroblock, keeping their order
     * (the converter checks macros in file order). A macro too big for any block gets a group of its own.
     */
    fun splitIntoBlocks(macros: List<Macro>): List<List<Macro>> {
        val groups = mutableListOf<MutableList<Macro>>()
        var size = 0
        for (macro in macros) {
            val bytes = macroBytes(macro)
            if (groups.isEmpty() || size + bytes > MAX_BLOCK_BYTES) {
                groups += mutableListOf(macro)
                size = BLOCK_HEADER_BYTES + bytes
            } else {
                groups.last() += macro
                size += bytes
            }
        }
        return groups
    }

    /** Problems of a single macro, as user-facing messages. */
    fun problems(macro: Macro): List<String> {
        val name = (listOf(macro.trigger) + macro.metas.map { it.toString() }).joinToString(" ")
        val result = mutableListOf<String>()
        if (macro.commands.size > MAX_COMMANDS) {
            result += "Macro '$name' has ${macro.commands.size} commands on press, the converter allows $MAX_COMMANDS."
        }
        val onBreak = macro.onBreak?.commands?.size ?: 0
        if (onBreak > MAX_COMMANDS) {
            result += "Macro '$name' has $onBreak commands on release, the converter allows $MAX_COMMANDS."
        }
        if (result.isEmpty() && !fitsInBlock(macro)) {
            result += "Macro '$name' is ${macroBytes(macro)} bytes and does not fit in a macroblock (max ${MAX_BLOCK_BYTES - BLOCK_HEADER_BYTES}). Use fewer commands."
        }
        return result
    }
}
