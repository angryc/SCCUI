package config

/**
 * In-memory model of a Soarer's Converter config file (syntax v1.0, see docs/config.html).
 *
 * The model is independent of the UI. [ConfigParser] reads text into it and [ConfigWriter]
 * writes it back. Comments are kept: [comments] on an item or entry are the full-line
 * comments directly above it, [comment] is a comment at the end of the same line.
 */
data class Config(val items: List<ConfigItem> = emptyList()) {
    inline fun <reified T : ConfigItem> itemsOf(): List<T> = items.filterIsInstance<T>()
}

sealed interface ConfigItem {
    val comments: List<String>
    val comment: String?
}

/**
 * Comment lines at the top level that belong to no item, followed by a blank line
 * (unless [blankLine] is false, which only happens for comments at the very end of a file).
 */
data class Spacer(
    override val comments: List<String> = emptyList(),
    val blankLine: Boolean = true,
) : ConfigItem {
    override val comment: String? get() = null
}

/** `force set1|set2|set3|set2ext` — disables keyboard type auto-detection. */
data class Force(
    val set: ScanSet,
    override val comments: List<String> = emptyList(),
    override val comment: String? = null,
) : ConfigItem

/** `include <file>` — processes another config file in place. */
data class Include(
    val file: String,
    override val comments: List<String> = emptyList(),
    override val comment: String? = null,
) : ConfigItem

/** `ifselect <0..7>|any`; [select] null means `any`. */
data class IfSelect(
    val select: Int?,
    override val comments: List<String> = emptyList(),
    override val comment: String? = null,
) : ConfigItem

/** `ifset [set1] [set2] [set3] [set2ext] [any]`; an empty list means `any`. */
data class IfSet(
    val sets: List<ScanSet>,
    override val comments: List<String> = emptyList(),
    override val comment: String? = null,
) : ConfigItem

/** `ifkeyboard <hex id>|any`; [keyboardId] null means `any`. */
data class IfKeyboard(
    val keyboardId: String?,
    override val comments: List<String> = emptyList(),
    override val comment: String? = null,
) : ConfigItem

data class RemapBlock(
    /** `layer <n>` inside the block; null means the base layer (0) without an explicit layer line. */
    val layer: Int?,
    val remaps: List<Remap>,
    /** Comment lines after the last entry, before `endblock`. */
    val trailingComments: List<String> = emptyList(),
    override val comments: List<String> = emptyList(),
    override val comment: String? = null,
) : ConfigItem {
    val effectiveLayer: Int get() = layer ?: 0
}

data class Remap(
    val from: String,
    val to: String,
    val comments: List<String> = emptyList(),
    val comment: String? = null,
)

data class LayerBlock(
    val entries: List<LayerEntry>,
    val trailingComments: List<String> = emptyList(),
    override val comments: List<String> = emptyList(),
    override val comment: String? = null,
) : ConfigItem

/** A combination of function keys (FN1..FN8) that activates [layer]. */
data class LayerEntry(
    val fnKeys: List<String>,
    val layer: Int,
    val comments: List<String> = emptyList(),
    val comment: String? = null,
)

data class MacroBlock(
    val macros: List<Macro>,
    val trailingComments: List<String> = emptyList(),
    override val comments: List<String> = emptyList(),
    override val comment: String? = null,
) : ConfigItem

data class Macro(
    /** The HID code that triggers the macro. */
    val trigger: String,
    /** Meta conditions that must all match, in file order. */
    val metas: List<MetaMatch> = emptyList(),
    /** Commands run on make (key down). */
    val commands: List<MacroCommand> = emptyList(),
    /** Commands run on break (key up); null when the macro has no `onbreak` section. */
    val onBreak: OnBreak? = null,
    /** Comment lines after the last command, before `endmacro`. */
    val trailingComments: List<String> = emptyList(),
    val comments: List<String> = emptyList(),
    val comment: String? = null,
)

data class OnBreak(
    val noRestoreMeta: Boolean = false,
    val commands: List<MacroCommand> = emptyList(),
    /** Comment lines directly above the `onbreak` line. */
    val comments: List<String> = emptyList(),
    /** Comment at the end of the `onbreak` line. */
    val comment: String? = null,
)

enum class Meta { CTRL, SHIFT, ALT, GUI }

enum class Side(val prefix: String) { ANY(""), LEFT("L"), RIGHT("R") }

/** One meta condition of a macro trigger, e.g. `LSHIFT` or `-ALT`. */
data class MetaMatch(val meta: Meta, val side: Side = Side.ANY, val pressed: Boolean = true) {
    override fun toString(): String = (if (pressed) "" else "-") + side.prefix + meta.name
}

/**
 * One macro command line. [name] is upper case (e.g. `PRESS`), [args] are the remaining tokens
 * as written (e.g. `["LSHIFT"]`, or `["CLEAR_META", "all"]` for `PUSH_META CLEAR_META all`).
 */
data class MacroCommand(
    val name: String,
    val args: List<String> = emptyList(),
    val comments: List<String> = emptyList(),
    val comment: String? = null,
) {
    val type: MacroCommandType? get() = MacroCommandType.find(name)
}

/** A line the parser could not interpret. It is written back unchanged so nothing gets lost. */
data class Unparsed(
    val text: String,
    override val comments: List<String> = emptyList(),
    override val comment: String? = null,
) : ConfigItem

enum class ScanSet(val keyword: String) {
    SET1("set1"), SET2("set2"), SET3("set3"), SET2EXT("set2ext");

    companion object {
        fun find(keyword: String): ScanSet? = entries.firstOrNull { it.keyword.equals(keyword, ignoreCase = true) }
    }
}

/** What a macro command expects after its name. */
enum class ArgKind {
    NONE,
    /** One HID code. */
    HID,
    /** One or more meta names (e.g. `lshift`, `ctrl`, `all`). */
    METAS,
    /** A delay in milliseconds. */
    MILLISECONDS,
    /** Another command with its own arguments (only PUSH_META). */
    COMMAND,
}

enum class MacroCommandType(val argKind: ArgKind, val description: String, val sinceVersion: String? = null) {
    NOP(ArgKind.NONE, "Does nothing"),
    PRESS(ArgKind.HID, "Press and release a key (MAKE then BREAK)"),
    MAKE(ArgKind.HID, "Press a key and hold it down"),
    BREAK(ArgKind.HID, "Release a key"),
    ASSIGN_META(ArgKind.METAS, "Set all metas to the given state"),
    SET_META(ArgKind.METAS, "Press the given metas"),
    CLEAR_META(ArgKind.METAS, "Release the given metas"),
    TOGGLE_META(ArgKind.METAS, "Toggle the given metas"),
    POP_META(ArgKind.NONE, "Restore metas from the last PUSH_META"),
    POP_ALL_META(ArgKind.NONE, "Restore metas from the first PUSH_META"),
    DELAY(ArgKind.MILLISECONDS, "Wait the given number of milliseconds"),
    CLEAR_ALL(ArgKind.NONE, "Internal use, e.g. after a buffer overrun"),
    BOOT(ArgKind.NONE, "Jump to the bootloader", sinceVersion = "1.0"),
    PUSH_META(ArgKind.COMMAND, "Save metas for later, then run the given command");

    companion object {
        fun find(name: String): MacroCommandType? = entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
    }
}

/** Meta names accepted by SET_META, CLEAR_META etc. */
val META_ARGUMENT_NAMES: List<String> = listOf(
    "lctrl", "lshift", "lalt", "lgui", "rctrl", "rshift", "ralt", "rgui", "ctrl", "shift", "alt", "gui", "all",
)
