package config

class DisassemblerException(message: String) : Exception(message)

/**
 * Turns a binary config (as read from the converter or made by [Assembler]) back into a [Config].
 * Replaces the bundled scdis. Assembling the result gives the same bytes again (see DisassemblerTest).
 *
 * The conditions in force for a block (ifselect, ifset, ifkeyboard) are written before it whenever
 * they change, so each block keeps exactly the conditions it had.
 */
object Disassembler {
    private val commandsByCode: Map<Int, MacroCommandType> = Assembler.COMMAND_CODES.entries.associate { it.value to it.key }
    private val sideNames = listOf("CTRL", "SHIFT", "ALT", "GUI")

    fun disassemble(bytes: ByteArray): Config {
        val b = IntArray(bytes.size) { bytes[it].toInt() and 0xFF }
        if (b.size < 6 || b[0] != 'S'.code || b[1] != 'C'.code) throw DisassemblerException("not a converter config (no SC header)")
        if (b[2] != Assembler.VERSION_MAJOR || b[3] != Assembler.VERSION_MINOR) {
            throw DisassemblerException("unsupported config version ${b[2]}.${b[3]}")
        }
        val items = mutableListOf<ConfigItem>()
        when (val f = b[4]) {
            0 -> {}
            in 1..4 -> items.add(Force(ScanSet.entries[f - 1]))
            else -> throw DisassemblerException("unknown force value $f")
        }
        var select = 0
        var sets = 0
        var keyboard = 0
        var pos = 6
        while (pos < b.size) {
            val len = b[pos]
            if (len < 2 || pos + len > b.size) throw DisassemblerException("block at byte $pos has a bad length ($len)")
            val block = Reader(b, pos + 1, pos + len, pos)
            val flags = block.next()
            val blockSets = if (flags and 0x40 != 0) block.next() else 0
            val blockKeyboard = if (flags and 0x80 != 0) block.next() or (block.next() shl 8) else 0
            val blockSelect = (flags shr 3) and 0x07
            if (blockSelect != select) {
                items.add(IfSelect(blockSelect.takeIf { it != 0 })); select = blockSelect
            }
            if (blockSets != sets) {
                items.add(IfSet(ScanSet.entries.filter { blockSets and (1 shl it.ordinal) != 0 })); sets = blockSets
            }
            if (blockKeyboard != keyboard) {
                items.add(IfKeyboard(if (blockKeyboard == 0) null else "%04X".format(blockKeyboard))); keyboard = blockKeyboard
            }
            items.add(
                when (flags and 0x07) {
                    0 -> layerBlock(block)
                    1 -> remapBlock(block)
                    2 -> macroBlock(block)
                    else -> throw DisassemblerException("block at byte $pos has an unknown type ${flags and 0x07}")
                }
            )
            block.requireEnd()
            pos += len
        }
        return Config(items)
    }

    fun disassembleToText(bytes: ByteArray, newline: String = "\n"): String = ConfigWriter.write(disassemble(bytes), newline)

    private class Reader(val b: IntArray, var pos: Int, val end: Int, val blockStart: Int) {
        fun next(): Int {
            if (pos >= end) throw DisassemblerException("block at byte $blockStart ends too early")
            return b[pos++]
        }
        fun requireEnd() {
            if (pos != end) throw DisassemblerException("block at byte $blockStart has ${end - pos} bytes left over")
        }
    }

    private fun key(code: Int): String =
        HidCodes.all.firstOrNull { it.code == code && it.kind == HidCodeKind.CODE }?.name
            ?: throw DisassemblerException("unknown key code 0x%02X".format(code))

    private fun layerBlock(r: Reader): LayerBlock {
        val count = r.next()
        return LayerBlock((1..count).map {
            val mask = r.next()
            LayerEntry((1..8).filter { mask and (1 shl (it - 1)) != 0 }.map { "FN$it" }, r.next())
        })
    }

    private fun remapBlock(r: Reader): RemapBlock {
        val layer = r.next()
        val count = r.next()
        return RemapBlock(layer, (1..count).map { Remap(key(r.next()), key(r.next())) })
    }

    private fun macroBlock(r: Reader): MacroBlock {
        val count = r.next()
        return MacroBlock((1..count).map {
            val trigger = key(r.next())
            val metas = metaMatches(r.next(), r.next())
            val makeCount = r.next() and 0x3F
            val breakFlags = r.next()
            val make = (1..makeCount).map { command(r.next(), r.next()) }
            val brk = (1..(breakFlags and 0x3F)).map { command(r.next(), r.next()) }
            val restore = breakFlags and 0x80 != 0
            Macro(trigger, metas, make, if (brk.isNotEmpty() || !restore) OnBreak(!restore, brk) else null)
        })
    }

    /** Meta conditions that assemble back to exactly [desired] and [matched]. */
    private fun metaMatches(desired: Int, matched: Int): List<MetaMatch> {
        val any = mutableListOf<MetaMatch>()
        val handed = mutableListOf<MetaMatch>()
        for (meta in Meta.entries) {
            val l = 1 shl meta.ordinal
            val r = l shl 4
            val dl = desired and l != 0; val dr = desired and r != 0
            val ml = matched and l != 0; val mr = matched and r != 0
            if (dr && !mr) {
                // Only "CTRL" (either side) sets a desired bit without its matched bit; it also sets the left side.
                if (!ml) throw DisassemblerException("macro metas %02X/%02X cannot be written as text".format(desired, matched))
                any.add(MetaMatch(meta, Side.ANY))
                if (!dl) handed.add(MetaMatch(meta, Side.LEFT, pressed = false))
            } else {
                if (dl && !ml) throw DisassemblerException("macro metas %02X/%02X cannot be written as text".format(desired, matched))
                if (ml) handed.add(MetaMatch(meta, Side.LEFT, pressed = dl))
                if (mr) handed.add(MetaMatch(meta, Side.RIGHT, pressed = dr))
            }
        }
        return any + handed
    }

    private fun command(code: Int, value: Int): MacroCommand {
        val type = commandsByCode[code and 0x7F] ?: throw DisassemblerException("unknown macro command 0x%02X".format(code))
        val args = when (type.argKind) {
            ArgKind.NONE -> emptyList()
            ArgKind.HID -> listOf(key(value))
            ArgKind.METAS -> metaNames(value)
            ArgKind.MILLISECONDS -> listOf(value.toString())
            ArgKind.COMMAND -> emptyList()
        }
        return if (code and Assembler.PUSH_META_FLAG != 0) {
            MacroCommand(MacroCommandType.PUSH_META.name, listOf(type.name) + args)
        } else {
            MacroCommand(type.name, args)
        }
    }

    private fun metaNames(value: Int): List<String> {
        if (value == 0xFF) return listOf("ALL")
        if (value == 0) throw DisassemblerException("meta command without metas")
        return Meta.entries.flatMap { meta ->
            val l = value and (1 shl meta.ordinal) != 0
            val r = value and (1 shl (meta.ordinal + 4)) != 0
            when {
                l && r -> listOf(sideNames[meta.ordinal])
                l -> listOf("L" + sideNames[meta.ordinal])
                r -> listOf("R" + sideNames[meta.ordinal])
                else -> emptyList()
            }
        }
    }
}
