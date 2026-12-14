package config

import java.nio.file.Files
import java.nio.file.Path

class AssemblerException(message: String) : Exception(message)

/**
 * Turns a config into the converter's binary format, byte for byte like Soarer's scas v1.10
 * (checked against the original in AssemblerTest). Replaces the bundled scas.
 *
 * Format: "SC", version 1 1, force byte, reserved 0, then the blocks. Each block is
 * length (whole block, one byte), flags, [scan sets], [keyboard id low, high], then:
 *  - layerblock: count, then (FN bit mask, layer) pairs
 *  - remapblock: layer, count, then (from, to) pairs
 *  - macroblock: count, then per macro: key, desired metas, matched metas, make count,
 *    break count | 0x80 unless norestoremeta, then (command, value) pairs for make and break.
 * Flags: block type (0 layer, 1 remap, 2 macro) | select << 3 | 0x40 if scan sets follow | 0x80 if a keyboard id follows.
 * Metas are one bit each: LCTRL 0x01, LSHIFT 0x02, LALT 0x04, LGUI 0x08, and the right ones << 4.
 */
object Assembler {
    const val VERSION_MAJOR = 1
    const val VERSION_MINOR = 1
    const val MAX_BLOCK_BYTES = 255

    /** Command codes in the binary; PUSH_META is a flag on another command. */
    val COMMAND_CODES: Map<MacroCommandType, Int> = mapOf(
        MacroCommandType.NOP to 0, MacroCommandType.PRESS to 1, MacroCommandType.MAKE to 2, MacroCommandType.BREAK to 3,
        MacroCommandType.ASSIGN_META to 4, MacroCommandType.SET_META to 5, MacroCommandType.CLEAR_META to 6,
        MacroCommandType.TOGGLE_META to 7, MacroCommandType.POP_META to 8, MacroCommandType.POP_ALL_META to 9,
        MacroCommandType.DELAY to 10, MacroCommandType.CLEAR_ALL to 11, MacroCommandType.BOOT to 12,
    )
    const val PUSH_META_FLAG = 0x80

    /** Meta names as scas takes them, and the aliases the parser also allows. */
    val META_BITS: Map<String, Int> = mapOf(
        "LCTRL" to 0x01, "LSHIFT" to 0x02, "LALT" to 0x04, "LGUI" to 0x08,
        "RCTRL" to 0x10, "RSHIFT" to 0x20, "RALT" to 0x40, "RGUI" to 0x80,
        "CTRL" to 0x11, "SHIFT" to 0x22, "ALT" to 0x44, "GUI" to 0x88, "ALL" to 0xFF,
        "LCONTROL" to 0x01, "RCONTROL" to 0x10, "CONTROL" to 0x11, "LWIN" to 0x08, "RWIN" to 0x80, "WIN" to 0x88,
    )

    private fun metaBit(meta: Meta) = 1 shl meta.ordinal

    /** Parses [text] and assembles it. Includes are read from [includeDir], or are an error without one. */
    fun assemble(text: String, includeDir: Path? = null): ByteArray {
        val result = ConfigParser.parse(text)
        result.issues.firstOrNull()?.let { throw AssemblerException("line ${it.line}: ${it.message}") }
        return assemble(result.config, includeDir)
    }

    fun assemble(config: Config, includeDir: Path? = null): ByteArray = State(includeDir).run {
        process(config, emptySet())
        val out = java.io.ByteArrayOutputStream()
        out.write('S'.code); out.write('C'.code); out.write(VERSION_MAJOR); out.write(VERSION_MINOR)
        out.write(force); out.write(0)
        blocks.forEach { out.write(it) }
        out.toByteArray()
    }

    private class State(val includeDir: Path?) {
        var force = 0
        var select = 0
        var sets = 0
        var keyboard = 0
        val blocks = mutableListOf<ByteArray>()

        fun process(config: Config, including: Set<Path>) {
            for (item in config.items) when (item) {
                is Spacer -> {}
                is Force -> force = item.set.ordinal + 1
                is Include -> include(item.file, including)
                is IfSelect -> select = when (val s = item.select) {
                    null -> 0
                    in 1..7 -> s
                    else -> throw AssemblerException("ifselect $s: use 1-7 or any")
                }
                is IfSet -> sets = item.sets.fold(0) { acc, s -> acc or (1 shl s.ordinal) }
                is IfKeyboard -> keyboard = item.keyboardId?.toInt(16) ?: 0
                is LayerBlock -> block(0) {
                    add(item.entries.size)
                    item.entries.forEach { e ->
                        val mask = e.fnKeys.fold(0) { acc, fn ->
                            val n = fn.uppercase().removePrefix("FN").toIntOrNull()
                            if (n == null || n !in 1..8) throw AssemblerException("layerblock: '$fn' is not FN1-FN8")
                            acc or (1 shl (n - 1))
                        }
                        if (e.layer !in 1..255) throw AssemblerException("layerblock: layer ${e.layer} must be 1-255")
                        add(mask); add(e.layer)
                    }
                }
                is RemapBlock -> block(1) {
                    if (item.effectiveLayer !in 0..255) throw AssemblerException("remapblock: layer ${item.layer} must be 0-255")
                    add(item.effectiveLayer)
                    add(item.remaps.size)
                    item.remaps.forEach { add(code(it.from)); add(code(it.to)) }
                }
                is MacroBlock -> block(2) {
                    add(item.macros.size)
                    item.macros.forEach { macro(it) }
                }
                is Unparsed -> throw AssemblerException("cannot assemble '${item.text}'")
            }
        }

        private fun include(file: String, including: Set<Path>) {
            val dir = includeDir ?: throw AssemblerException("include $file: included files are not supported here")
            val path = dir.resolve(file).normalize()
            if (path in including) throw AssemblerException("include $file: the file includes itself")
            if (!Files.isRegularFile(path)) throw AssemblerException("include $file: file not found")
            val result = ConfigParser.parse(Files.readString(path))
            result.issues.firstOrNull()?.let { throw AssemblerException("$file line ${it.line}: ${it.message}") }
            process(result.config, including + path)
        }

        private fun block(type: Int, body: MutableList<Int>.() -> Unit) {
            val bytes = mutableListOf(0, type or (select shl 3) or (if (sets != 0) 0x40 else 0) or (if (keyboard != 0) 0x80 else 0))
            if (sets != 0) bytes.add(sets)
            if (keyboard != 0) { bytes.add(keyboard and 0xFF); bytes.add(keyboard shr 8) }
            bytes.body()
            if (bytes.size > MAX_BLOCK_BYTES) throw AssemblerException("block too large (${bytes.size} bytes, at most $MAX_BLOCK_BYTES)")
            bytes[0] = bytes.size
            blocks.add(ByteArray(bytes.size) { bytes[it].toByte() })
        }

        private fun MutableList<Int>.macro(macro: Macro) {
            var desired = 0
            var matched = 0
            for (m in macro.metas) {
                val bits = when (m.side) {
                    Side.LEFT -> metaBit(m.meta)
                    Side.RIGHT -> metaBit(m.meta) shl 4
                    Side.ANY -> metaBit(m.meta) or (metaBit(m.meta) shl 4)
                }
                if (!m.pressed) {
                    desired = desired and bits.inv()
                    matched = matched or bits
                } else {
                    desired = desired or bits
                    matched = matched or (if (m.side == Side.ANY) bits and 0x0F else bits)
                }
            }
            val make = macro.commands
            val brk = macro.onBreak?.commands.orEmpty()
            if (make.size > MacroLimits.MAX_COMMANDS || brk.size > MacroLimits.MAX_COMMANDS) {
                throw AssemblerException("macro ${macro.trigger}: macro too long (at most ${MacroLimits.MAX_COMMANDS} commands each on make and on break)")
            }
            add(code(macro.trigger)); add(desired and 0xFF); add(matched and 0xFF)
            add(make.size)
            add(brk.size or (if (macro.onBreak?.noRestoreMeta == true) 0 else 0x80))
            (make + brk).forEach { command(macro, it.name, it.args) }
        }

        private fun MutableList<Int>.command(macro: Macro, name: String, args: List<String>, pushed: Boolean = false) {
            val type = MacroCommandType.find(name) ?: throw AssemblerException("macro ${macro.trigger}: unknown command '$name'")
            if (type == MacroCommandType.PUSH_META) {
                if (pushed || args.isEmpty()) throw AssemblerException("macro ${macro.trigger}: PUSH_META needs a command after it")
                return command(macro, args[0], args.drop(1), pushed = true)
            }
            val value = when (type.argKind) {
                ArgKind.NONE -> 0
                ArgKind.HID -> code(args.firstOrNull() ?: throw AssemblerException("macro ${macro.trigger}: $name needs a key"))
                ArgKind.METAS -> {
                    if (args.isEmpty()) throw AssemblerException("macro ${macro.trigger}: $name needs metas")
                    args.fold(0) { acc, a -> acc or (META_BITS[a.uppercase()] ?: throw AssemblerException("macro ${macro.trigger}: unknown meta '$a'")) }
                }
                ArgKind.MILLISECONDS -> args.firstOrNull()?.toIntOrNull()?.takeIf { it in 0..MacroLimits.MAX_DELAY_MS }
                    ?: throw AssemblerException("macro ${macro.trigger}: $name needs 0-${MacroLimits.MAX_DELAY_MS}")
                ArgKind.COMMAND -> error("handled above")
            }
            add(COMMAND_CODES.getValue(type) or (if (pushed) PUSH_META_FLAG else 0))
            add(value)
        }

        private fun code(name: String): Int {
            val code = HidCodes.find(name)?.code ?: throw AssemblerException("unknown key code '$name'")
            return code
        }
    }
}
