package window

import SCCUIApplicationState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Notification
import androidx.compose.ui.window.WindowState
import common.AppPaths
import common.getKeyboard
import config.Config
import config.ConfigItem
import config.ConfigParser
import config.ConfigWriter
import config.ConfigValidator
import config.MacroLimits
import config.Force
import config.ScanSet
import config.MacroCommandType
import config.ArgKind
import config.OnBreak
import config.IfKeyboard
import config.IfSelect
import config.IfSet
import config.LayerBlock
import config.LayerEntry
import config.MacroBlock
import config.MacroCommand
import config.Meta
import config.MetaMatch
import config.ParseIssue
import config.Remap
import config.RemapBlock
import config.Side
import converter.ConverterToolException
import converter.ConverterTools
import converter.MAX_SETTINGS_BYTES
import java.nio.file.Files
import common.getKeyboards
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import util.AlertDialogResult
import java.io.File
import java.nio.charset.Charset
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.readLines


data class Key(
    var name: String,
    var label: String,
    //val HID: String,
    val width: Double,
    val height: Double,
    //val color: String,
    var backgroundColor: Color,
    //var mapTo: String? = null,
    var mapTo: MutableList<String?>,
    var row: Int? = null,
    var column: Int? = null
    //val description: String
)
data class MappingKey(
    var name: String,
    val HID: String,
    val description: String
)

data class Macro(
    var name: String,
    var trigger: String,
    var metaTriggers: MutableList<MacroMetaTrigger>,
    var index: Int,
    val actions: MutableList<MacroAction>,
    /** Release all metas before the actions (CLEAR_META all), so held modifiers do not change them. */
    var clearMetaFirst: Boolean = true,
    /** onbreak norestoremeta: keep the metas as the macro left them when the key is released. */
    var noRestoreMeta: Boolean = false,
)
data class MacroMetaTrigger(
    var pressed: Boolean,
    var leftRight: String,
    var keyName: String
)

data class MacroAction(
    /** The command's value: a key for PRESS/MAKE/BREAK, metas, milliseconds, or a command for PUSH_META. */
    var keyName: String,
    var action: String,
    var index: Int,
    /** Run when the trigger key is released (onbreak) instead of when it is pressed. */
    var onBreak: Boolean = false,
)

data class Actions(
    var action: String,
    val description: String
)


class SCCUIWindowState(
    private val application: SCCUIApplicationState,
    path: Path?,
    private val exit: (SCCUIWindowState) -> Unit
) {

    // ########## GENERAL #############


    private var _notifications = Channel<NotepadWindowNotification>(0)
    val notifications: Flow<NotepadWindowNotification> get() = _notifications.receiveAsFlow()

    val window = WindowState(height = 1000.dp, width = 1700.dp)
    val defaultWidth = 40.dp
    val defaultHeight = 40.dp

    var mExpanded = mutableStateListOf(false, false, false, false, false, false, false)
    var mTextFieldSize = mutableStateListOf(Size.Zero, Size.Zero, Size.Zero, Size.Zero, Size.Zero, Size.Zero, Size.Zero)

    var flashSource by mutableStateOf("Flash from config above")
    var statusText by mutableStateOf("")

    var checkedConfigState by mutableStateOf(false)
    var checkedLayerState by mutableStateOf(false)
    var checkedMacroState by mutableStateOf(false)

    val activeButtonTextColor = Color.Black //Color.White
    val inactiveButtonTextColor = Color.LightGray
    val activeButtonColor = Color.LightGray //Color(0xFF0000AA)
    val inactiveButtonColor = Color(0xFF0000AA) //Color.LightGray
    val backgroundColor = Color(0xFF0000AA) //Color.LightGray
    val borderColor = Color.LightGray
    val textColor = Color.LightGray

    val oldFont = FontFamily.Monospace
    /*var oldFont = FontFamily(
        Font(
            //resource = File(System.getProperty("compose.application.resources.dir")).toString()+ "/VT323-Regular.ttf",
            //resource = "fonts/ModernDOS8x14.ttf",
            resource = "VT323-Regular.ttf",
            //resource = "fonts/Perfect DOS VGA 437.ttf",
            weight = FontWeight.W400,
            style = FontStyle.Normal
        )
    )*/

    fun readSettings() {
        val file = listOf(AppPaths.settingsFile, AppPaths.resourcesDir.resolve("settings.txt")).firstOrNull { Files.exists(it) }
        isInit = true
        if (file == null) return
        try {
            Files.readAllLines(file).forEach {
                val s = it.trim().split(":")
                if (s.size < 2) return@forEach
                when {
                    s[0].contains("showConfig") -> checkedConfigState = s[1].contains("true")
                    s[0].contains("showLayers") -> checkedLayerState = s[1].contains("true")
                    s[0].contains("showMacros") -> checkedMacroState = s[1].contains("true")
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            statusText = "Cannot read settings from $file"
        }
    }






    // ############  INPUT  #############

    private val tools by lazy { ConverterTools(AppPaths.resourcesDir) }
    private val toolScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Set while a converter tool runs, so the UI can disable its buttons. */
    var isBusy by mutableStateOf(false)
        private set

    /** Problems found in the config that was last opened or read. */
    var issues by mutableStateOf<List<ParseIssue>>(emptyList())
        private set

    /** Config items outside the edited section, or that the UI cannot show. They are written back unchanged. */
    private var keptItems: List<ConfigItem> by mutableStateOf(emptyList())
    /** Where in [keptItems] the blocks of the edited section are written. */
    private var insertAt: Int = 0
    /** True when the edited select has no section in the file yet: it is appended with ifselect lines. */
    private var appendSection: Boolean = false
    /** Remaps per layer for keys that are not on the selected keyboard. */
    private var keptRemaps: Map<Int, List<Remap>> = emptyMap()

    /** Warnings from [ConfigValidator] for the current config. */
    var warnings by mutableStateOf<List<String>>(emptyList())
        private set

    /**
     * The alternative config being edited: null is the base config (no ifselect condition),
     * 1..7 is the section after `ifselect n`. A key mapped to SELECT_n switches section n on and off.
     */
    var selectScope by mutableStateOf<Int?>(null)
        private set

    fun selectScopeClicked(scope: Int?) {
        if (scope == selectScope) return
        val wasChanged = isChanged
        val config = buildConfig()
        selectScope = scope
        loadConfig(config)
        isChanged = wasChanged
        layerButtonClicked(0)
        statusText = if (scope == null) "Editing the base config, which is always active."
        else "Editing alternative config $scope. It is active while SELECT_$scope is toggled on. Map a key to SELECT_$scope in the base config to switch it."
    }

    /** Scan code set forced with `force`, or null for auto-detection. */
    val forceSet: ScanSet? get() = keptItems.filterIsInstance<Force>().firstOrNull()?.set

    fun forceSetChosen(set: ScanSet?) {
        val existing = keptItems.indexOfFirst { it is Force }
        val list = keptItems.toMutableList()
        if (existing >= 0) {
            if (set == null) {
                list.removeAt(existing)
                if (insertAt > existing) insertAt--
            } else {
                list[existing] = (list[existing] as Force).copy(set = set)
            }
        } else if (set != null) {
            list.add(0, Force(set))
            insertAt++
        }
        keptItems = list
        rebuildOutput()
    }

    // read config from Soarer's Converter
    fun read() {
        if (isBusy) return
        toolScope.launch {
            isBusy = true
            statusText = "Reading config from converter..."
            try {
                val text = tools.read()
                path = null
                loadText(text)
                statusText = "Config was read." + issueSummary()
            } catch (e: ConverterToolException) {
                statusText = e.message ?: "Reading failed."
            } finally {
                isBusy = false
            }
        }
    }

    // read config from file
    private fun open(path: Path) {
        try {
            val text = Files.readString(path, Charset.defaultCharset())
            this.path = path
            loadText(text)
            statusText = "Opened ${path.fileName}." + issueSummary()
        } catch (e: Exception) {
            e.printStackTrace()
            statusText = "Cannot read $path"
        }
    }

    // ########### CONFIG TEXT #############

    /** True while the config text window is open. */
    var configTextOpen by mutableStateOf(false)
        private set
    var configTextDraft by mutableStateOf("")

    fun openConfigText() {
        if (!isInit) return
        configTextDraft = output
        configTextOpen = true
    }

    fun closeConfigText() {
        configTextOpen = false
    }

    /** Takes the edited text as the new config. */
    fun applyConfigText() {
        val wasChanged = isChanged || configTextDraft != output
        loadText(configTextDraft)
        isChanged = wasChanged
        configTextOpen = false
        statusText = "Config text applied." + issueSummary()
    }

    private fun issueSummary(): String = when (issues.size) {
        0 -> if (warnings.isEmpty()) "" else " ${warnings.size} hint(s), see View > Config text."
        1 -> " Warning in line ${issues[0].line}: ${issues[0].message}"
        else -> " ${issues.size} warnings, first in line ${issues[0].line}: ${issues[0].message}"
    }

    private fun loadText(text: String) {
        val result = ConfigParser.parse(text)
        issues = result.issues
        loadConfig(result.config)
        isChanged = false
    }

    /** Fills the UI state from [config] for the current [selectScope]. Everything else is kept for writing back. */
    private fun loadConfig(config: Config) {
        isInit = true
        warnings = ConfigValidator.validate(config)
        // reset UI state
        rows.forEach { row -> row.forEach { key -> for (l in key.mapTo.indices) key.mapTo[l] = null } }
        for (i in 1 until fnKey.size) fnKey[i] = ""
        layerKey.forEach { for (i in it.indices) it[i] = 0 }
        macros.clear()

        val kept = mutableListOf<ConfigItem>()
        var firstHandled = -1
        var firstCondition = -1
        var sectionStart = -1
        val remapsOffKeyboard = mutableMapOf<Int, MutableList<Remap>>()
        val uiMacros = mutableListOf<config.Macro>()
        var select: Int? = null
        var setCondition = false
        var keyboardCondition = false

        for (item in config.items) {
            when (item) {
                is IfSelect -> select = item.select?.takeIf { it != 0 } // select 0 is always active
                is IfSet -> setCondition = item.sets.isNotEmpty()
                is IfKeyboard -> keyboardCondition = item.keyboardId != null
                else -> {}
            }
            if ((item is IfSelect || item is IfSet || item is IfKeyboard) && firstCondition < 0) firstCondition = kept.size
            val inScope = select == selectScope && !setCondition && !keyboardCondition
            val handled = inScope && when (item) {
                is RemapBlock -> {
                    item.remaps.forEach { remap ->
                        if (remap.to.startsWith("FN") && item.effectiveLayer == 0) {
                            val slot = remap.to.removePrefix("FN").toIntOrNull()
                            if (slot != null && slot in 1 until fnKey.size) fnKey[slot] = remap.from
                        }
                        if (!setMapTo(listOf(remap.from, remap.to), item.effectiveLayer)) {
                            remapsOffKeyboard.getOrPut(item.effectiveLayer) { mutableListOf() } += remap
                        }
                    }
                    true
                }
                is LayerBlock -> {
                    item.entries.forEach { entry ->
                        entry.fnKeys.take(4).forEachIndexed { i, fn ->
                            val slot = fn.removePrefix("FN").toIntOrNull() ?: 0
                            if (entry.layer < layerKey.size) layerKey[entry.layer][i] = slot
                        }
                    }
                    true
                }
                is MacroBlock -> {
                    uiMacros += item.macros
                    true
                }
                else -> false
            }
            if (handled) {
                if (firstHandled < 0) firstHandled = kept.size
            } else {
                kept += item
                if (item is IfSelect && item.select == selectScope && selectScope != null && !setCondition && !keyboardCondition && sectionStart < 0) {
                    sectionStart = kept.size
                }
            }
        }
        keptItems = kept
        keptRemaps = remapsOffKeyboard
        appendSection = false
        insertAt = when {
            firstHandled >= 0 -> firstHandled
            selectScope == null -> if (firstCondition >= 0) firstCondition else kept.size
            sectionStart >= 0 -> sectionStart
            else -> {
                appendSection = true
                kept.size
            }
        }

        uiMacros.forEachIndexed { index, m -> macros.add(toUiMacro(m, index)) }
        layer = 0
        createNewMacro()
        rebuildOutput()
    }

    private fun toUiMacro(m: config.Macro, index: Int): Macro {
        val metas = m.metas.map { MacroMetaTrigger(it.pressed, it.side.prefix, it.meta.name) }.toMutableList()
        val first = m.commands.firstOrNull()
        val clearFirst = first != null && first.name == "CLEAR_META" && first.args.map(String::lowercase) == listOf("all")
        val make = if (clearFirst) m.commands.drop(1) else m.commands
        val actions = (make.map { it to false } + m.onBreak?.commands.orEmpty().map { it to true })
            .mapIndexed { i, (c, onBreak) -> MacroAction(c.args.joinToString(" "), c.name, i, onBreak) }
            .toMutableList()
        return Macro(
            m.comment?.takeIf { it.isNotBlank() } ?: m.trigger, m.trigger, metas, index, actions,
            clearMetaFirst = clearFirst, noRestoreMeta = m.onBreak?.noRestoreMeta ?: false,
        )
    }

    private fun fromUiMacro(m: Macro): config.Macro {
        val metas = m.metaTriggers.filter { it.keyName != "" }.map { t ->
            MetaMatch(Meta.valueOf(t.keyName), when (t.leftRight) { "L" -> Side.LEFT; "R" -> Side.RIGHT; else -> Side.ANY }, t.pressed)
        }
        fun command(a: MacroAction) = MacroCommand(a.action, a.keyName.trim().split(Regex("\\s+")).filter { it.isNotEmpty() })
        val valid = m.actions.filter { a ->
            val type = MacroCommandType.find(a.action)
            a.action != "" && (type?.argKind == ArgKind.NONE || type?.argKind == ArgKind.COMMAND || a.keyName.isNotBlank())
        }
        val make = (if (m.clearMetaFirst) listOf(MacroCommand("CLEAR_META", listOf("all"))) else emptyList()) +
            valid.filter { !it.onBreak }.map(::command)
        val release = valid.filter { it.onBreak }.map(::command)
        val onBreak = if (release.isNotEmpty() || m.noRestoreMeta) OnBreak(m.noRestoreMeta, release) else null
        return config.Macro(m.trigger, metas, make, onBreak, comment = m.name)
    }

    /** Builds the config model from the UI state plus everything that was kept from the loaded config. */
    fun buildConfig(): Config {
        val blocks = mutableListOf<ConfigItem>()
        val layerEntries = layerKey.mapIndexedNotNull { l, keys ->
            val fns = keys.filter { it != 0 }.map { "FN$it" }
            if (l == 0 || fns.isEmpty()) null else LayerEntry(fns, l)
        }
        if (layerEntries.isNotEmpty()) blocks += LayerBlock(layerEntries)
        for (l in 0 until remapblockLayers) {
            val remaps = rows.flatten().mapNotNull { key -> key.mapTo.getOrNull(l)?.let { Remap(key.name, it) } } + keptRemaps[l].orEmpty()
            if (remaps.isNotEmpty()) blocks += RemapBlock(if (l == 0) null else l, remaps)
        }
        val allMacros = macros.filter { it.trigger != "" }.map(::fromUiMacro)
        // A macroblock holds at most 255 bytes, so larger sets of macros go into several blocks.
        MacroLimits.splitIntoBlocks(allMacros).forEach { blocks += MacroBlock(it) }

        val items = keptItems.toMutableList()
        if (appendSection && blocks.isNotEmpty()) {
            blocks.add(0, IfSelect(selectScope))
            blocks += IfSelect(null)
        }
        items.addAll(insertAt.coerceAtMost(items.size), blocks)
        return Config(items)
    }

    private val remapblockLayers = 9

    /**
     * Increased whenever the config changes. Key mappings live in plain lists that Compose does not
     * observe, so the keyboard reads this to redraw after a config is read, opened or edited.
     */
    var configVersion by mutableStateOf(0)
        private set

    private fun rebuildOutput() {
        if (!isInit) return
        output = ConfigWriter.write(buildConfig())
        configVersion++
    }






    // ###########   LAYERS   ###########



    var layerButtonColor = mutableStateListOf(activeButtonColor, inactiveButtonColor, inactiveButtonColor, inactiveButtonColor, inactiveButtonColor, inactiveButtonColor, inactiveButtonColor, inactiveButtonColor, inactiveButtonColor)
    var layerButtonTextColor = mutableStateListOf(activeButtonTextColor, inactiveButtonTextColor, inactiveButtonTextColor, inactiveButtonTextColor, inactiveButtonTextColor, inactiveButtonTextColor, inactiveButtonTextColor, inactiveButtonTextColor, inactiveButtonTextColor)

    private var _layer by mutableStateOf(0)
    var layer: Int
        get() = _layer
        set(value) {
            check(isInit)
            _layer = value
            isChanged = true
        }


    //these are for temp storage until "apply" is pressed
    var layerKeyNameTemp = mutableStateListOf("", "", "", "")
    var layerKeyDescriptionTemp = mutableStateListOf("", "", "", "")

    //these are used to create the output
    private var fnKey = mutableStateListOf("not used but needed", "", "", "", "", "", "", "", "")
    private var layerKey = mutableStateListOf(mutableListOf(0,0,0,0), mutableListOf(0,0,0,0), mutableListOf(0,0,0,0), mutableListOf(0,0,0,0), mutableListOf(0,0,0,0), mutableListOf(0,0,0,0), mutableListOf(0,0,0,0), mutableListOf(0,0,0,0), mutableListOf(0,0,0,0))

    fun layerButtonClicked(layerArgs: Int) {
        macroMode = false

        if (layerArgs == 0) {
            statusText = "Click on a key to map it to another."
        } else {
            statusText = "Select 1, 2 or 3 keys to access the layer. And then click on a key to map it to another."
        }

        layer = layerArgs
        for (i in 0..2) {
            if (layerKey[layerArgs][i] != 0) {
                layerKeyNameTemp[i] = fnKey[layerKey[layerArgs][i]]
            }
            if (fnKey[layerKey[layerArgs][i]] != "" && layerKey[layerArgs][i] != 0 && mappingKeys.indexOfFirst { it.name == fnKey[layerKey[layerArgs][i]] } != -1) {
                layerKeyDescriptionTemp[i] = mappingKeys[mappingKeys.indexOfFirst { it.name == fnKey[layerKey[layerArgs][i]] }].description
            } else { //this is only done to update the variable and therefore the UI
                layerKeyDescriptionTemp[i] = ""
                labelTemp = ""
                mapToTemp = ""
                mapToDescriptionTemp = ""
            }
        }

        updateRemapblockOutput(layerArgs)
        updateLayerblockOutput()
    }

    fun applyLayerKeyButtonPressed() {

        for (x in 0..2) {
            var found = false
            var i = 1
            while (i < 9) {
                if (fnKey[i] == layerKeyNameTemp[x] && layerKeyNameTemp[x] != "") { //look for already existing mappings
                    layerKey[layer][x] = i
                    setMapTo(listOf(layerKeyNameTemp[x], "FN" + i), 0)
                    found = true
                    break
                }
                i++
            }
            if (!found) {
                i = 1
                while (i < 9) {
                    if (fnKey[i] == "" && layerKeyNameTemp[x] != "NOMAPPING" && layerKeyNameTemp[x] != "") { //create new mapping in empty slot
                        //println(state.layerKeyName[x])
                        fnKey[i] = layerKeyNameTemp[x]
                        //println(state.fnKey[i])
                        layerKey[layer][x] = i
                        setMapTo(listOf(layerKeyNameTemp[x], "FN"+i), 0)
                        break

                    } else if (layerKeyNameTemp[x] == "NOMAPPING"){
                        layerKey[layer][x] = 0
                        //setMapTo(listOf(layerKeyNameTemp[x], null), 0)
                    }
                    i++
                }
            }
            clearUnusedFnKeys()

        }
        statusText = "Layer Keys saved."
        /*
        for (x in 0..2) {
            println(layerKey[layer][x])
        } */
        updateLayerblockOutput()
        updateRemapblockOutput(0)

    }

    fun updateLayerblockOutput() {
        rebuildOutput()
    }

    private fun clearUnusedFnKeys() {

        for (f in 1..8) {
            var exists = false
            for (l in 0..7) {
                if (exists) {break}
                for (i in 0..3) {
                    if (layerKey[l][i] == f) {
                        exists = true
                        break
                    }
                }
            }
            if (!exists) {
                setMapTo(listOf(fnKey[f], null), 0)
                fnKey[f] = ""

            }
        }
    }





    // ########### Keyboard #############

    var keyboard by mutableStateOf(0)
    var keyboards = getKeyboards()











    // ########### MACROS #############

    // master data
    var metaTriggerChoices = listOf("Left pressed", "Left pressed, Right not pressed", "Left and Right pressed", "Right pressed", "Right pressed and Left not pressed", "Left and Right not pressed", "Left not pressed", "Right not pressed", "Any pressed", "Any not pressed", "")
    val actions = listOf(Actions("PRESS", "Press down & let go"), Actions("MAKE", "Press down & hold"), Actions("BREAK", "Let go")) +
        MacroCommandType.entries.filter { it.argKind != ArgKind.HID }.map { Actions(it.name, "${it.name}: ${it.description}") }

    fun actionArgKind(action: String): ArgKind? = MacroCommandType.find(action)?.argKind

    var macroButtonColor by mutableStateOf(inactiveButtonColor)
    var macroButtonTextColor by mutableStateOf(inactiveButtonTextColor)

    // states
    var macroMode by mutableStateOf(false)
    var selectedMacro by mutableStateOf(0)
    var mExpandedMetaTrigger = mutableStateListOf(false, false, false, false)
    var mTextFieldSizeMetaTrigger = mutableStateListOf(Size.Zero, Size.Zero, Size.Zero, Size.Zero)
    var mExpandedAction = mutableStateListOf(false)
    var mTextFieldSizeAction = mutableStateListOf(Size.Zero)
    var mExpandedActionKey = mutableStateListOf(false)
    var mTextFieldSizeActionKey = mutableStateListOf(Size.Zero)

    // data to persist
    var macros = mutableStateListOf(Macro("New", "", mutableListOf(MacroMetaTrigger(false, "", "")), 0, mutableListOf(MacroAction("", "", 0))))


    // temp storage until "apply" is pressed
    var macroNameTemp by mutableStateOf("")
    var triggerKeyTemp by mutableStateOf("")
    var triggerKeyDescriptionTemp by mutableStateOf("")
    var metaTriggersTemp = mutableStateListOf("", "", "", "")
    var actionTemp = mutableStateListOf("")
    var actionDescriptionTemp = mutableStateListOf("")
    var actionKeyTemp = mutableStateListOf("")
    var actionKeyDescriptionTemp = mutableStateListOf("")
    var actionOnBreakTemp = mutableStateListOf(false)
    var clearMetaFirstTemp by mutableStateOf(true)
    var noRestoreMetaTemp by mutableStateOf(false)


    fun macrolistClicked (macro: Macro) {
        macroNameTemp = macro.name
        selectedMacro = macro.index
        triggerKeyTemp = macro.trigger
        if (mappingKeys.indexOfFirst { mappingskeys -> mappingskeys.name == macro.trigger } != -1) {
            triggerKeyDescriptionTemp =
                mappingKeys[mappingKeys.indexOfFirst { mappingskeys -> mappingskeys.name == macro.trigger }].description
        } else { triggerKeyDescriptionTemp = "" }
        // Meta Triggers
        for (i in 0  .. 3) {
            var keyName = ""
            when (i) {
                0 -> { keyName = "CTRL" }
                1 -> { keyName = "SHIFT" }
                2 -> { keyName = "ALT" }
                3 -> { keyName = "GUI"}
            }
            val metaTriggersCurrentMeta = macros[selectedMacro].metaTriggers.filter { it.keyName == keyName }

            if (metaTriggersCurrentMeta.size == 1) {
                if (metaTriggersCurrentMeta[0].pressed) {
                    when (metaTriggersCurrentMeta[0].leftRight) {
                        "L" -> {
                            metaTriggersTemp[i] = "Left pressed"
                        }
                        "R" -> {
                            metaTriggersTemp[i] = "Right pressed"
                        }
                        else -> {
                            metaTriggersTemp[i] = "Any pressed"
                        }
                    }
                } else {
                    when (metaTriggersCurrentMeta[0].leftRight) {
                        "L" -> {
                            metaTriggersTemp[i] = "Left not pressed"
                        }
                        "R" -> {
                            metaTriggersTemp[i] = "Right not pressed"
                        }
                        else -> {
                            metaTriggersTemp[i] = "Any not pressed"
                        }
                    }
                }
            } else if (metaTriggersCurrentMeta.size == 2) {
                if (metaTriggersCurrentMeta[0].pressed && metaTriggersCurrentMeta[1].pressed) {
                    metaTriggersTemp[i] = "Left and Right pressed"
                }
                else if (!metaTriggersCurrentMeta[0].pressed && !metaTriggersCurrentMeta[1].pressed) {
                    metaTriggersTemp[i] = "Left and Right not pressed"
                }
                else {
                    if ((metaTriggersCurrentMeta[0].pressed && metaTriggersCurrentMeta[0].leftRight == "R") || (metaTriggersCurrentMeta[1].pressed && metaTriggersCurrentMeta[1].leftRight == "R")) {
                        metaTriggersTemp[i] = "Right Pressed and Left not pressed"
                    } else {
                        metaTriggersTemp[i] = "Left pressed, Right not pressed"
                    }
                }
            } else {
                metaTriggersTemp[i] = ""
            }


        }

        //Actions
        clearMetaFirstTemp = macro.clearMetaFirst
        noRestoreMetaTemp = macro.noRestoreMeta
        actionTemp.clear(); actionDescriptionTemp.clear(); actionKeyTemp.clear(); actionKeyDescriptionTemp.clear(); actionOnBreakTemp.clear()
        macro.actions.forEach { a ->
            actionTemp.add(a.action)
            actionDescriptionTemp.add(actions.firstOrNull { it.action == a.action }?.description ?: a.action)
            actionKeyTemp.add(a.keyName)
            actionKeyDescriptionTemp.add(
                if (actionArgKind(a.action) == ArgKind.HID) mappingKeys.firstOrNull { it.name == a.keyName }?.description ?: a.keyName
                else a.keyName
            )
            actionOnBreakTemp.add(a.onBreak)
        }
        while (mExpandedAction.size < macro.actions.size) mExpandedAction.add(false)
        while (mTextFieldSizeAction.size < macro.actions.size) mTextFieldSizeAction.add(Size.Zero)
        while (mExpandedActionKey.size < macro.actions.size) mExpandedActionKey.add(false)
        while (mTextFieldSizeActionKey.size < macro.actions.size) mTextFieldSizeActionKey.add(Size.Zero)
    }

    /** Commands of the macro being edited on press and on release, as the converter counts them. */
    fun editedCommandCounts(): Pair<Int, Int> {
        val filled = actionTemp.indices.filter { actionTemp[it] != "" }
        val onPress = filled.count { !actionOnBreakTemp.getOrElse(it) { false } } + if (clearMetaFirstTemp) 1 else 0
        return onPress to filled.count { actionOnBreakTemp.getOrElse(it) { false } }
    }

    /** Moves action [from] to [to] in all temp lists. */
    fun swapActions(from: Int, to: Int) {
        listOf(actionTemp, actionDescriptionTemp, actionKeyTemp, actionKeyDescriptionTemp).forEach { java.util.Collections.swap(it, from, to) }
        java.util.Collections.swap(actionOnBreakTemp, from, to)
    }

    fun removeAction(index: Int) {
        if (index !in actionTemp.indices) return
        actionTemp.removeAt(index); actionDescriptionTemp.removeAt(index); actionKeyTemp.removeAt(index)
        actionKeyDescriptionTemp.removeAt(index); actionOnBreakTemp.removeAt(index)
        val actionsList = macros[selectedMacro].actions
        if (actionsList.isNotEmpty()) actionsList.removeAt(actionsList.size - 1)
        actionsList.forEachIndexed { i, a -> a.index = i }
        macroMode = false
        macroMode = true
    }

    fun addActionButtonClicked () {
        val index = macros[selectedMacro].actions.size
        macros[selectedMacro].actions.add(MacroAction("", "", index))
        actionTemp.add("")
        actionDescriptionTemp.add("")
        actionKeyTemp.add("")
        actionKeyDescriptionTemp.add("")
        actionOnBreakTemp.add(false)
        mExpandedAction.add(false)
        mTextFieldSizeAction.add(Size.Zero)
        mExpandedActionKey.add(false)
        mTextFieldSizeActionKey.add(Size.Zero)
        macroMode = false
        macroMode = true
    }

    fun saveMacroButtonPressed() {
        if (triggerKeyTemp != "" && triggerKeyTemp != "NOMAPPING") {
            if (macroNameTemp == "New") {
                macros[selectedMacro].name = triggerKeyDescriptionTemp
            } else {
                macros[selectedMacro].name = macroNameTemp
            }
            macros[selectedMacro].trigger = triggerKeyTemp
            macros[selectedMacro].metaTriggers.clear()
            for (i in 0 until metaTriggersTemp.size) {
                var keyName = ""
                when (i) {
                    0 -> { keyName = "CTRL" }
                    1 -> { keyName = "SHIFT" }
                    2 -> { keyName = "ALT" }
                    3 -> { keyName = "GUI"}
                }
                when (metaTriggersTemp[i]) {
                    "Left pressed" -> { macros[selectedMacro].metaTriggers.add(MacroMetaTrigger(true, "L", keyName)) }
                    "Left pressed, Right not pressed" -> {
                        macros[selectedMacro].metaTriggers.add(MacroMetaTrigger(true, "L", keyName))
                        macros[selectedMacro].metaTriggers.add(MacroMetaTrigger(false, "R", keyName))
                    }
                    "Left and Right pressed" -> {
                        macros[selectedMacro].metaTriggers.add(MacroMetaTrigger(true, "L", keyName))
                        macros[selectedMacro].metaTriggers.add(MacroMetaTrigger(true, "R", keyName))
                    }
                    "Right pressed" -> {
                        macros[selectedMacro].metaTriggers.add(MacroMetaTrigger(true, "R", keyName))
                    }
                    "Right pressed and Left not pressed" -> {
                        macros[selectedMacro].metaTriggers.add(MacroMetaTrigger(false, "L", keyName))
                        macros[selectedMacro].metaTriggers.add(MacroMetaTrigger(true, "R", keyName))
                    }
                    "Left and Right not pressed" -> {
                        macros[selectedMacro].metaTriggers.add(MacroMetaTrigger(false, "L", keyName))
                        macros[selectedMacro].metaTriggers.add(MacroMetaTrigger(false, "R", keyName))
                    }
                    "Any pressed" -> {
                        macros[selectedMacro].metaTriggers.add(MacroMetaTrigger(true, "", keyName))
                    }
                    "Left not pressed" -> {
                        macros[selectedMacro].metaTriggers.add(MacroMetaTrigger(false, "L", keyName))
                    }
                    "Right not pressed" -> {
                        macros[selectedMacro].metaTriggers.add(MacroMetaTrigger(false, "R", keyName))
                    }
                    "Any not pressed" -> {
                        macros[selectedMacro].metaTriggers.add(MacroMetaTrigger(false, "", keyName))
                    }
                    "" -> {
                        macros[selectedMacro].metaTriggers.add(MacroMetaTrigger(false, "", ""))
                    }

                }

            }
            macros[selectedMacro].actions.clear()
            for (i in 0 until actionTemp.size) {
                macros[selectedMacro].actions.add(MacroAction(actionKeyTemp[i], actionTemp[i], i, actionOnBreakTemp.getOrElse(i) { false }))
            }
            macros[selectedMacro].clearMetaFirst = clearMetaFirstTemp
            macros[selectedMacro].noRestoreMeta = noRestoreMetaTemp
            val problems = MacroLimits.problems(fromUiMacro(macros[selectedMacro]))
            statusText = if (problems.isEmpty()) "Macro saved." else "Macro saved, but it cannot be flashed: " + problems.joinToString(" ")
        } else {
            statusText = "Please fill all fields before you save."
        }
        if (macros[0].trigger != "") {
            createNewMacro()
            selectedMacro += 1
        }
        updateMacroblockOutput()
    }

    private fun createNewMacro() {
        var i = 1 // because index 0 will be the newly added macro below
        macros.forEach {
            it.index = i
            i++
        }
        macros.add(0, Macro("New", "", mutableListOf(MacroMetaTrigger(false, "", "")), 0, mutableListOf(MacroAction("", "", 0))))
    }

    private fun updateMacroblockOutput() {
        rebuildOutput()
    }








    // ########### MAPPINGS #############

    // master data
    val mappingKeys = mutableListOf(MappingKey("NOMAPPING", "-1", "No Mapping"), MappingKey("UNASSIGNED", "00", "No Event"), MappingKey("OVERRUN_ERROR", "01", "Overrun Error"), MappingKey("POST_FAIL", "02", "POST Fail"), MappingKey("ERROR_UNDEFINED", "03", "ErrorUndefined"), MappingKey("A", "04", "a A"), MappingKey("B", "05", "b B"), MappingKey("C", "06", "c C"), MappingKey("D", "07", "d D"), MappingKey("E", "08", "e E"), MappingKey("F", "09", "f F"), MappingKey("G", "0A", "g G"), MappingKey("H", "0B", "h H"), MappingKey("I", "0C", "i I"), MappingKey("J", "0D", "j J"), MappingKey("K", "0E", "k K"), MappingKey("L", "0F", "l L"), MappingKey("M", "10", "m M"), MappingKey("N", "11", "n N"), MappingKey("O", "12", "o O"), MappingKey("P", "13", "p P"), MappingKey("Q", "14", "q Q"), MappingKey("R", "15", "r R"), MappingKey("S", "16", "s S"), MappingKey("T", "17", "t T"), MappingKey("U", "18", "u U"), MappingKey("V", "19", "v V"), MappingKey("W", "1A", "w W"), MappingKey("X", "1B", "x X"), MappingKey("Y", "1C", "y Y (de: z Z )"), MappingKey("Z", "1D", "z Z (de: y Y )"), MappingKey("1", "1E", "1 !"), MappingKey("2", "1F", "2 @ (de: \" )"), MappingKey("3", "20", "3 # (de: § )"), MappingKey("4", "21", "4 $"), MappingKey("5", "22", "5 %"), MappingKey("6", "23", "6 ^ (de: & )"), MappingKey("7", "24", "7 & (de: / {)"), MappingKey("8", "25", "8 * (de: ( [ )"), MappingKey("9", "26", "9 ( (de: ) ] )"), MappingKey("0", "27", "0 ) (de: = } )"), MappingKey("ENTER", "28", "Return"), MappingKey("ESC", "29", "Escape"), MappingKey("BACKSPACE", "2A", "Backspace"), MappingKey("TAB", "2B", "Tab"), MappingKey("SPACE", "2C", "Space"), MappingKey("MINUS", "2D", "- _ (de: ß ? \\ )"), MappingKey("EQUAL", "2E", "= + (de: ´ `)"), MappingKey("LEFT_BRACE", "2F", "[ { (de: ü Ü)"), MappingKey("RIGHT_BRACE", "30", "] } (de: + * ~ )"), MappingKey("BACKSLASH", "31", "\\ | (de: # ' )"), MappingKey("EUROPE_1", "32", "Europe 1 (use BACKSLASH instead)"), MappingKey("SEMICOLON", "33", "; : (de: ö Ö )"), MappingKey("QUOTE", "34", "' \" (de: # ' )"), MappingKey("BACK_QUOTE", "35", "` ~ (de: < > )"), MappingKey("COMMA", "36", ", < (de: ; )"), MappingKey("PERIOD", "37", ". > (de: : )"), MappingKey("SLASH", "38", "/ ? (de: - _ )"), MappingKey("CAPS_LOCK", "39", "Caps Lock"), MappingKey("F1", "3A", "F1"), MappingKey("F2", "3B", "F2"), MappingKey("F3", "3C", "F3"), MappingKey("F4", "3D", "F4"), MappingKey("F5", "3E", "F5"), MappingKey("F6", "3F", "F6"), MappingKey("F7", "40", "F7"), MappingKey("F8", "41", "F8"), MappingKey("F9", "42", "F9"), MappingKey("F10", "43", "F10"), MappingKey("F11", "44", "F11"), MappingKey("F12", "45", "F12"), MappingKey("PRINTSCREEN", "46", "Print Screen"), MappingKey("SCROLL_LOCK", "47", "Scroll Lock"), MappingKey("PAUSE", "48", "Pause"), MappingKey("INSERT", "49", "Insert"), MappingKey("HOME", "4A", "Home"), MappingKey("PAGE_UP", "4B", "Page Up"), MappingKey("DELETE", "4C", "Delete"), MappingKey("END", "4D", "End"), MappingKey("PAGE_DOWN", "4E", "Page Down"), MappingKey("RIGHT", "4F", "Right Arrow"), MappingKey("LEFT", "50", "Left Arrow"), MappingKey("DOWN", "51", "Down Arrow"), MappingKey("UP", "52", "Up Arrow"), MappingKey("NUM_LOCK", "53", "Num Lock"), MappingKey("PAD_SLASH", "54", "Keypad /"), MappingKey("PAD_ASTERIX", "55", "Keypad *"), MappingKey("PAD_MINUS", "56", "Keypad -"), MappingKey("PAD_PLUS", "57", "Keypad +"), MappingKey("PAD_ENTER", "58", "Keypad Enter"), MappingKey("PAD_1", "59", "Keypad 1 End"), MappingKey("PAD_2", "5A", "Keypad 2 Down"), MappingKey("PAD_3", "5B", "Keypad 3 PageDn"), MappingKey("PAD_4", "5C", "Keypad 4 Left"), MappingKey("PAD_5", "5D", "Keypad 5"), MappingKey("PAD_6", "5E", "Keypad 6 Right"), MappingKey("PAD_7", "5F", "Keypad 7 Home"), MappingKey("PAD_8", "60", "Keypad 8 Up"), MappingKey("PAD_9", "61", "Keypad 9 PageUp"), MappingKey("PAD_0", "62", "Keypad 0 Insert"), MappingKey("PAD_PERIOD", "63", "Keypad . Delete"), MappingKey("EUROPE_2", "64", "Europe 2"), MappingKey("APP", "65", "App (Windows Menu)"), MappingKey("POWER", "66", "Keyboard Power"), MappingKey("PAD_EQUALS", "67", "Keypad ="), MappingKey("F13", "68", "F13"), MappingKey("F14", "69", "F14"), MappingKey("F15", "6A", "F15"), MappingKey("F16", "6B", "F16"), MappingKey("F17", "6C", "F17"), MappingKey("F18", "6D", "F18"), MappingKey("F19", "6E", "F19"), MappingKey("F20", "6F", "F20"), MappingKey("F21", "70", "F21"), MappingKey("F22", "71", "F22"), MappingKey("F23", "72", "F23"), MappingKey("F24", "73", "F24"), MappingKey("EXECUTE", "74", "Keyboard Execute"), MappingKey("HELP", "75", "Keyboard Help"), MappingKey("MENU", "76", "Keyboard Menu"), MappingKey("SELECT", "77", "Keyboard Select"), MappingKey("STOP", "78", "Keyboard Stop"), MappingKey("AGAIN", "79", "Keyboard Again"), MappingKey("UNDO", "7A", "Keyboard Undo"), MappingKey("CUT", "7B", "Keyboard Cut"), MappingKey("COPY", "7C", "Keyboard Copy"), MappingKey("PASTE", "7D", "Keyboard Paste"), MappingKey("FIND", "7E", "Keyboard Find"), MappingKey("MUTE", "7F", "Keyboard Mute"), MappingKey("VOLUME_UP", "80", "Keyboard Volume Up"), MappingKey("VOLUME_DOWN", "81", "Keyboard Volume Dn"), MappingKey("LOCKING_CAPS_LOCK", "82", "Keyboard Locking Caps Lock"), MappingKey("LOCKING_NUM_LOCK", "83", "Keyboard Locking Num Lock"), MappingKey("LOCKING_SCROLL_LOCK", "84", "Keyboard Locking Scroll Lock"), MappingKey("PAD_COMMA", "85", "Keypad comma (Brazilian Keypad .)"), MappingKey("EQUAL_SIGN", "86", "Keyboard Equal Sign"), MappingKey("INTERNATIONAL_1", "87", "Keyboard Int'l 1 (Ro)"), MappingKey("INTERNATIONAL_2", "88", "Keyboard Intl'2 (Katakana/Hiragana)"), MappingKey("INTERNATIONAL_3", "89", "Keyboard Int'l 2 (Yen)"), MappingKey("INTERNATIONAL_4", "8A", "Keyboard Int'l 4 (Henkan)"), MappingKey("INTERNATIONAL_5", "8B", "Keyboard Int'l 5 (Muhenkan)"), MappingKey("INTERNATIONAL_6", "8C", "Keyboard Int'l 6 (PC9800 Keypad comma)"), MappingKey("INTERNATIONAL_7", "8D", "Keyboard Int'l 7"), MappingKey("INTERNATIONAL_8", "8E", "Keyboard Int'l 8"), MappingKey("INTERNATIONAL_9", "8F", "Keyboard Int'l 9"), MappingKey("LANG_1", "90", "Keyboard Lang 1 (Hanguel/English)"), MappingKey("LANG_2", "91", "Keyboard Lang 2 (Hanja)"), MappingKey("LANG_3", "92", "Keyboard Lang 3 (Katakana)"), MappingKey("LANG_4", "93", "Keyboard Lang 4 (Hiragana)"), MappingKey("LANG_5", "94", "Keyboard Lang 5 (Zenkaku/Hankaku)"), MappingKey("LANG_6", "95", "Keyboard Lang 6"), MappingKey("LANG_7", "96", "Keyboard Lang 7"), MappingKey("LANG_8", "97", "Keyboard Lang 8"), MappingKey("LANG_9", "98", "Keyboard Lang 9"), MappingKey("ALTERNATE_ERASE", "99", "Keyboard Alternate Erase"), MappingKey("SYSREQ_ATTN", "9A", "Keyboard SysReq/Attention"), MappingKey("CANCEL", "9B", "Keyboard Cancel"), MappingKey("CLEAR", "9C", "Keyboard Clear (use DELETE instead)"), MappingKey("PRIOR", "9D", "Keyboard Prior"), MappingKey("RETURN", "9E", "Keyboard Return"), MappingKey("SEPARATOR", "9F", "Keyboard Separator"), MappingKey("OUT", "A0", "Keyboard Out"), MappingKey("OPER", "A1", "Keyboard Oper"), MappingKey("CLEAR_AGAIN", "A2", "Keyboard Clear/Again"), MappingKey("CRSEL_PROPS", "A3", "Keyboard CrSel/Props"), MappingKey("EXSEL", "A4", "Keyboard ExSel"), MappingKey("SYSTEM_POWER", "A8", "System Power"), MappingKey("SYSTEM_SLEEP", "A9", "System Sleep"), MappingKey("SYSTEM_WAKE", "AA", "System Wake"), MappingKey("AUX1", "AB", "Auxiliary key 1"), MappingKey("AUX2", "AC", "Auxiliary key 2"), MappingKey("AUX3", "AD", "Auxiliary key 3"), MappingKey("AUX4", "AE", "Auxiliary key 4"), MappingKey("AUX5", "AF", "Auxiliary key 5"), MappingKey("EXTRA_LALT", "B1", "AT-F extra pad lhs of space"), MappingKey("EXTRA_PAD_PLUS", "B2", "Term extra pad bottom of keypad +"), MappingKey("EXTRA_RALT", "B3", "AT-F extra pad rhs of space"), MappingKey("EXTRA_EUROPE_2", "B4", "AT-F extra pad lhs of enter"), MappingKey("EXTRA_BACKSLASH", "B5", "AT-F extra pad top of enter"), MappingKey("EXTRA_INSERT", "B6", "AT-F extra pad lhs of Insert"), MappingKey("EXTRA_F1", "B7", "122-key Terminal lhs F1"), MappingKey("EXTRA_F2", "B8", "122-key Terminal lhs F2"), MappingKey("EXTRA_F3", "B9", "122-key Terminal lhs F3"), MappingKey("EXTRA_F4", "BA", "122-key Terminal lhs F4"), MappingKey("EXTRA_F5", "BB", "122-key Terminal lhs F5"), MappingKey("EXTRA_F6", "BC", "122-key Terminal lhs F6"), MappingKey("EXTRA_F7", "BD", "122-key Terminal lhs F7"), MappingKey("EXTRA_F8", "BE", "122-key Terminal lhs F8"), MappingKey("EXTRA_F9", "BF", "122-key Terminal lhs F9"), MappingKey("EXTRA_F10", "C0", "122-key Terminal lhs F10"), MappingKey("EXTRA_SYSRQ", "C2", "Sys Req (AT 84-key)"), MappingKey("FN1", "D0", "Function layer key 1"), MappingKey("FN2", "D1", "Function layer key 2"), MappingKey("FN3", "D2", "Function layer key 3"), MappingKey("FN4", "D3", "Function layer key 4"), MappingKey("FN5", "D4", "Function layer key 5"), MappingKey("FN6", "D5", "Function layer key 6"), MappingKey("FN7", "D6", "Function layer key 7"), MappingKey("FN8", "D7", "Function layer key 8"), MappingKey("SELECT_0", "D8", "Select reset"), MappingKey("SELECT_1", "D9", "Select 1 toggle"), MappingKey("SELECT_2", "DA", "Select 2 toggle"), MappingKey("SELECT_3", "DB", "Select 3 toggle"), MappingKey("SELECT_4", "DC", "Select 4 toggle"), MappingKey("SELECT_5", "DD", "Select 5 toggle"), MappingKey("SELECT_6", "DE", "Select 6 toggle"), MappingKey("SELECT_7", "DF", "Select 7 toggle"), MappingKey("LCTRL", "E0", "Left Control"), MappingKey("LSHIFT", "E1", "Left Shift"), MappingKey("LALT", "E2", "Left Alt"), MappingKey("LGUI", "E3", "Left GUI (Left Windows)"), MappingKey("RCTRL", "E4", "Right Control"), MappingKey("RSHIFT", "E5", "Right Shift"), MappingKey("RALT", "E6", "Right Alt"), MappingKey("RGUI", "E7", "Right GUI (Right Windows)"), MappingKey("MEDIA_NEXT_TRACK", "E8", "Scan Next Track"), MappingKey("MEDIA_PREV_TRACK", "E9", "Scan Previous Track"), MappingKey("MEDIA_STOP", "EA", "Stop"), MappingKey("MEDIA_PLAY_PAUSE", "EB", "Play/ Pause"), MappingKey("MEDIA_MUTE", "EC", "Mute"), MappingKey("MEDIA_BASS_BOOST", "ED", "Bass Boost"), MappingKey("MEDIA_LOUDNESS", "EE", "Loudness"), MappingKey("MEDIA_VOLUME_UP", "EF", "Volume Up"), MappingKey("MEDIA_VOLUME_DOWN", "F0", "Volume Down"), MappingKey("MEDIA_BASS_UP", "F1", "Bass Up"), MappingKey("MEDIA_BASS_DOWN", "F2", "Bass Down"), MappingKey("MEDIA_TREBLE_UP", "F3", "Treble Up"), MappingKey("MEDIA_TREBLE_DOWN", "F4", "Treble Down"), MappingKey("MEDIA_MEDIA_SELECT", "F5", "Media Select"), MappingKey("MEDIA_MAIL", "F6", "Mail"), MappingKey("MEDIA_CALCULATOR", "F7", "Calculator"), MappingKey("MEDIA_MY_COMPUTER", "F8", "My Computer"), MappingKey("MEDIA_WWW_SEARCH", "F9", "WWW Search"), MappingKey("MEDIA_WWW_HOME", "FA", "WWW Home"), MappingKey("MEDIA_WWW_BACK", "FB", "WWW Back"), MappingKey("MEDIA_WWW_FORWARD", "FC", "WWW Forward"), MappingKey("MEDIA_WWW_STOP", "FD", "WWW Stop"), MappingKey("MEDIA_WWW_REFRESH", "FE", "WWW Refresh"), MappingKey("MEDIA_WWW_FAVORITES", "FF", "WWW Favorites"))
    var mappingKeysDropDown = mappingKeys

    // states
    var foundMappingKeys = mutableStateListOf(mappingKeys[0])

    // data to persist
    var rows = mutableStateListOf(mutableListOf(Key("","",0.0,1.0, Color.LightGray, mutableListOf(null, null, null, null, null, null, null, null, null))), mutableListOf(Key("","",0.0,1.0, Color.LightGray, mutableListOf(null, null, null, null, null, null, null, null, null))), mutableListOf(Key("","",0.0,1.0, Color.LightGray, mutableListOf(null, null, null, null, null, null, null, null, null))), mutableListOf(Key("","",0.0,1.0, Color.LightGray, mutableListOf(null, null, null, null, null, null, null, null, null))), mutableListOf(Key("","",0.0,1.0, Color.LightGray, mutableListOf(null, null, null, null, null, null, null, null, null))), mutableListOf(Key("","",0.0,1.0, Color.LightGray, mutableListOf(null, null, null, null, null, null, null, null, null))), mutableListOf(Key("","",0.0,1.0, Color.LightGray, mutableListOf(null, null, null, null, null, null, null, null, null))), mutableListOf(Key("","",0.0,1.0, Color.LightGray, mutableListOf(null, null, null, null, null, null, null, null, null))))

    // temp variables
    var labelTemp by mutableStateOf("")
    var nameTemp by mutableStateOf("")
    var mapToTemp by mutableStateOf("")
    var mapToDescriptionTemp by mutableStateOf("")
    var rowTemp: Int by mutableStateOf(1)
    var columnTemp: Int by mutableStateOf(1)

    fun initKeyboard(index: Int) {
        // Keep the current config: re-apply it to the new layout after the keys are rebuilt.
        val current = if (isInit) buildConfig() else null
        val wasChanged = isChanged
        rows = mutableStateListOf(mutableListOf(Key("","",0.0,1.0, Color.LightGray, mutableListOf(null, null, null, null, null, null, null, null, null))), mutableListOf(Key("","",0.0,1.0, Color.LightGray, mutableListOf(null, null, null, null, null, null, null, null, null))), mutableListOf(Key("","",0.0,1.0, Color.LightGray, mutableListOf(null, null, null, null, null, null, null, null, null))), mutableListOf(Key("","",0.0,1.0, Color.LightGray, mutableListOf(null, null, null, null, null, null, null, null, null))), mutableListOf(Key("","",0.0,1.0, Color.LightGray, mutableListOf(null, null, null, null, null, null, null, null, null))), mutableListOf(Key("","",0.0,1.0, Color.LightGray, mutableListOf(null, null, null, null, null, null, null, null, null))), mutableListOf(Key("","",0.0,1.0, Color.LightGray, mutableListOf(null, null, null, null, null, null, null, null, null))), mutableListOf(Key("","",0.0,1.0, Color.LightGray, mutableListOf(null, null, null, null, null, null, null, null, null))))
        val keyboard = getKeyboard(index)
        var r = 0
        keyboard.rows.forEach() {
            var k = 0
            keyboard.rows[r].forEach() {
                rows[r].add(Key(keyboard.rows[r][k].name, keyboard.rows[r][k].label, keyboard.rows[r][k].width, keyboard.rows[r][k].height, keyboard.rows[r][k].backgroundColor, mutableListOf(null, null, null, null, null, null, null, null, null)))
                k++
            }
            r++
        }
        if (current != null) {
            loadConfig(current)
            isChanged = wasChanged
        }
    }

    fun applyMapToButtonPressed() {
        //rows[row][column].label = label //maybe activate later, if changed labels are persisted in file
        if (rows[rowTemp][columnTemp].mapTo[layer] != null) {
            if (!rows[rowTemp][columnTemp].mapTo[layer]!!.startsWith("FN")) { //FN keys cannot be overwritten!
                if (mapToTemp == "NOMAPPING") { //delete mapping
                    rows[rowTemp][columnTemp].mapTo[layer] = null
                    mapToTemp = ""
                    mapToDescriptionTemp = ""
                } else {
                    rows[rowTemp][columnTemp].mapTo[layer] = mapToTemp
                    statusText = "Mapping saved."
                }
            } else {
                statusText = "Function keys cannot be overwritten. Select relevant layer and deselect key there."
            }
        } else {
            if (mapToTemp == "") {
                statusText = "Mapping NOT saved, because no key to map to was selected."
            } else {
                rows[rowTemp][columnTemp].mapTo[layer] = mapToTemp
                statusText = "Mapping saved."
            }
        }
        updateRemapblockOutput(layer)
    }


    /** Sets the mapping of the key named s[0] on [layer] to s[1]. Returns false if the key is not on the keyboard. */
    private fun setMapTo(s: List<String?>, layer: Int): Boolean {
        var found = false
        rows.forEach { row ->
            row.forEach {
                if (s[0] == it.name) {
                    it.mapTo[layer] = s[1]
                    it.label += " " // only done to update UI ...
                    it.label.trim()
                    found = true
                }
            }
        }
        return found
    }


    fun updateRemapblockOutput(layer: Int) {
        rebuildOutput()
    }







    // ########### OUTPUT ##############



    private var _output by mutableStateOf("")
    var output: String
        get() = _output
        set(value) {
            check(isInit)
            if (value != _output) isChanged = true
            _output = value
        }

    var path by mutableStateOf(path)
        private set

    var isChanged by mutableStateOf(false)
        private set

    val openDialog = DialogState<Path?>()
    val saveDialog = DialogState<Path?>()
    val selectDialog = DialogState<Path?>()
    val exitDialog = DialogState<AlertDialogResult>()
    val flashDialog = DialogState<AlertDialogResult>()


    fun writeSettings() {
        val settingsOutput = "showConfig:$checkedConfigState\nshowLayers:$checkedLayerState\nshowMacros:$checkedMacroState\n"
        try {
            Files.writeString(AppPaths.settingsFile, settingsOutput)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }


    //assemble and write file to Soarer's Converter / ask user before flashing
    fun prepareFlash(scope: CoroutineScope) {
        if (isBusy) return
        scope.launch {
            val text = if (flashSource == "Flash from file") {
                val file = selectDialog.awaitResult() ?: return@launch
                try {
                    withContext(Dispatchers.IO) { Files.readString(file) }
                } catch (e: Exception) {
                    statusText = "Cannot read $file"
                    return@launch
                }
            } else {
                output
            }
            flashConverter(text)
        }
    }

    /** Text of the flash confirmation, including the config size. */
    var flashQuestion by mutableStateOf("Flash?")
        private set

    private suspend fun flashConverter(configText: String) {
        isBusy = true
        try {
            statusText = "Assembling config..."
            val binary = tools.assemble(configText, path?.parent)
            val size = tools.settingsSize(binary)
            val sizeText = "$size / $MAX_SETTINGS_BYTES bytes"
            if (size > MAX_SETTINGS_BYTES) {
                statusText = "Config is too big for the converter: $sizeText. Remove some remaps or macros. Nothing was flashed."
                return
            }
            statusText = "Created binary file for flashing ($sizeText)."
            flashQuestion = "Flash config ($sizeText)?"
            isBusy = false
            if (!askToFlash()) {
                statusText = "Flashing cancelled."
                return
            }
            isBusy = true
            statusText = "Flashing converter ($sizeText)..."
            tools.write(binary)
            statusText = "Soarer's Converter flashed ($sizeText)."
        } catch (e: ConverterToolException) {
            statusText = e.message ?: "Flashing failed."
        } finally {
            isBusy = false
        }
    }

    private fun isWindows(): Boolean {
        return System.getProperty("os.name").lowercase().contains("win")
    }










    var isInit by mutableStateOf(false)
        private set


    fun run() {
        if (path != null) {
            open(path!!)
        } else {
            initNew()
        }
    }



    private fun initNew() {
        _output = ""
        isInit = true
        isChanged = false
    }


    suspend fun open() {
        if (askToSave()) {
            val path = openDialog.awaitResult()
            if (path != null) {
                open(path)
            }
        }
    }


    suspend fun save(): Boolean {
        check(isInit)
        if (path == null) {
            val path = saveDialog.awaitResult()
            if (path != null) {
                save(path)
                return true
            }
        } else {
            save(path!!)
            return true
        }
        return false
    }


    private var saveJob: Job? = null

    private suspend fun save(path: Path) {
        isChanged = false
        this.path = path

        saveJob?.cancel()
        saveJob = path.launchSaving(output)

        try {
            saveJob?.join()
            _notifications.trySend(NotepadWindowNotification.SaveSuccess(path))
        } catch (e: Exception) {
            isChanged = true
            e.printStackTrace()
            _notifications.trySend(NotepadWindowNotification.SaveError(path))
        }
    }



    suspend fun exit(): Boolean {
        return if (askToSave()) {
            exit(this)
            true
        } else {
            false
        }
    }

    private suspend fun askToSave(): Boolean {
        if (isChanged) {
            when (exitDialog.awaitResult()) {
                AlertDialogResult.Yes -> {
                    if (save()) {
                        return true
                    }
                }
                AlertDialogResult.No -> {
                    return true
                }
                AlertDialogResult.Cancel -> return false
            }
        } else {
            return true
        }

        return false
    }

    private suspend fun askToFlash(): Boolean {
            when (flashDialog.awaitResult()) {
                AlertDialogResult.Yes -> return true
                AlertDialogResult.No -> return false
                AlertDialogResult.Cancel -> return false
            }
    }


    fun sendNotification(notification: Notification) {
        application.sendNotification(notification)
    }
}

@OptIn(DelicateCoroutinesApi::class)
private fun Path.launchSaving(text: String) = GlobalScope.launch {
    writeTextAsync(text)
}

private suspend fun Path.writeTextAsync(text: String) = withContext(Dispatchers.IO) {
    toFile().writeText(text)
}

/*
private suspend fun Path.readTextAsync() = withContext(Dispatchers.IO) {
    toFile().readText()
}*/

sealed class NotepadWindowNotification {
    class SaveSuccess(val path: Path) : NotepadWindowNotification()
    class SaveError(val path: Path) : NotepadWindowNotification()
}

class DialogState<T> {
    private var onResult: CompletableDeferred<T>? by mutableStateOf(null)

    val isAwaiting get() = onResult != null

    suspend fun awaitResult(): T {
        onResult = CompletableDeferred()
        val result = onResult!!.await()
        onResult = null
        return result
    }

    fun onResult(result: T) = onResult!!.complete(result)
}