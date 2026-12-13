package config

/**
 * Checks a parsed [Config] for things that are valid syntax but probably not what the user meant.
 * The parser already reports syntax errors; these are hints shown alongside them.
 */
object ConfigValidator {

    fun validate(config: Config): List<String> {
        val warnings = mutableListOf<String>()
        val remapBlocks = config.itemsOf<RemapBlock>()
        val layerEntries = config.itemsOf<LayerBlock>().flatMap { it.entries }
        val macros = config.itemsOf<MacroBlock>().flatMap { it.macros }
        val hasInclude = config.itemsOf<Include>().isNotEmpty()

        // Function keys that select a layer must be produced by some key.
        val producedFn = remapBlocks.filter { it.effectiveLayer == 0 }.flatMap { it.remaps }.map { it.to }.toSet()
        layerEntries.flatMap { it.fnKeys }.distinct().filter { it !in producedFn }.forEach {
            if (!hasInclude) warnings += "$it selects a layer, but no key is mapped to $it."
        }

        // Layers with remaps need a way to reach them.
        val reachable = layerEntries.map { it.layer }.toSet()
        remapBlocks.map { it.effectiveLayer }.filter { it > 0 && it !in reachable }.distinct().forEach {
            if (!hasInclude) warnings += "Layer $it has remaps, but no function key combination in a layerblock selects it."
        }

        // The same key remapped twice in one remapblock: only one mapping can win.
        remapBlocks.forEach { block ->
            block.remaps.groupBy { it.from }.filter { it.value.size > 1 }.keys.forEach {
                warnings += "$it is remapped more than once in the same block (layer ${block.effectiveLayer})."
            }
        }

        // Macros are checked in file order and the first match runs, so a macro whose conditions
        // are a subset of a later macro's (same trigger) hides the later one.
        macros.forEachIndexed { i, later ->
            macros.subList(0, i).firstOrNull { earlier ->
                earlier.trigger == later.trigger && later.metas.containsAll(earlier.metas)
            }?.let { earlier ->
                val desc = { m: Macro -> (listOf(m.trigger) + m.metas.map { it.toString() }).joinToString(" ") }
                warnings += "Macro '${desc(later)}' never runs, because macro '${desc(earlier)}' comes first and matches too. Move the more specific macro up."
            }
        }

        // Size limits of macros and macroblocks.
        macros.forEach { warnings += MacroLimits.problems(it) }
        config.itemsOf<MacroBlock>().forEach { block ->
            val bytes = MacroLimits.blockBytes(block.macros)
            if (bytes > MacroLimits.MAX_BLOCK_BYTES && block.macros.all { MacroLimits.problems(it).isEmpty() }) {
                warnings += "A macroblock with ${block.macros.size} macros is $bytes bytes, the converter allows ${MacroLimits.MAX_BLOCK_BYTES}. Split it into several macroblocks."
            }
        }

        // Selects: a SELECT_n code toggles ifselect n sections.
        val outputs = remapBlocks.flatMap { it.remaps }.map { it.to } +
            macros.flatMap { it.commands + it.onBreak?.commands.orEmpty() }.flatMap { it.args }.map { it.uppercase() }
        val usedSelects = outputs.mapNotNull { SELECT.matchEntire(it)?.groupValues?.get(1)?.toInt() }.filter { it > 0 }.toSet()
        val sections = config.itemsOf<IfSelect>().mapNotNull { it.select }.filter { it > 0 }.toSet()
        if (!hasInclude) {
            (usedSelects - sections).sorted().forEach { warnings += "SELECT_$it is used, but there is no 'ifselect $it' section to switch." }
            (sections - usedSelects).sorted().forEach { warnings += "There is an 'ifselect $it' section, but no key outputs SELECT_$it to switch it on." }
        }
        return warnings
    }

    private val SELECT = Regex("SELECT_([0-7])")
}
