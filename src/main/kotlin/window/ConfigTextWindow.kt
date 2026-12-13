package window

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Button
import androidx.compose.material.ButtonDefaults
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindow
import androidx.compose.ui.window.rememberDialogState
import config.ConfigParser
import config.ConfigValidator

/**
 * Shows the full config as text. Everything the converter supports can be edited here, also what
 * the graphical editor does not show yet. Problems are listed below the text while typing.
 */
@Composable
fun ConfigTextWindow(state: SCCUIWindowState) {
    DialogWindow(
        onCloseRequest = { state.closeConfigText() },
        state = rememberDialogState(width = 900.dp, height = 800.dp),
        title = "Config text - Soarer's Converter Config UI",
    ) {
        val draft = state.configTextDraft
        val result = remember(draft) { ConfigParser.parse(draft) }
        val warnings = remember(result) { ConfigValidator.validate(result.config) }
        Column(Modifier.fillMaxSize().background(state.backgroundColor).padding(10.dp)) {
            Box(Modifier.weight(1f).fillMaxWidth().border(2.dp, state.borderColor).padding(8.dp)) {
                BasicTextField(
                    value = draft,
                    onValueChange = { state.configTextDraft = it },
                    textStyle = TextStyle(color = state.textColor, fontFamily = state.oldFont),
                    cursorBrush = SolidColor(state.textColor),
                    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                )
            }
            val messages = result.issues.map { "Line ${it.line}: ${it.message}" } + warnings.map { "Hint: $it" }
            Column(Modifier.heightIn(max = 160.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(0.dp, 8.dp)) {
                if (messages.isEmpty()) {
                    Text("No problems found.", color = state.textColor, fontFamily = state.oldFont)
                } else {
                    messages.forEach { Text(it, color = Color(0xFFFFFF55), fontFamily = state.oldFont) }
                }
            }
            Row {
                Button(
                    onClick = { state.applyConfigText() },
                    shape = RectangleShape,
                    colors = ButtonDefaults.buttonColors(state.activeButtonColor),
                ) { Text("Apply", fontFamily = state.oldFont, color = state.activeButtonTextColor) }
                Spacer(Modifier.width(20.dp))
                Button(
                    onClick = { state.closeConfigText() },
                    shape = RectangleShape,
                    colors = ButtonDefaults.buttonColors(state.activeButtonColor),
                ) { Text("Cancel", fontFamily = state.oldFont, color = state.activeButtonTextColor) }
            }
        }
    }
}
