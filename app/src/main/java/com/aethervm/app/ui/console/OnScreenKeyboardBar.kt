package com.aethervm.app.ui.console

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aethervm.app.core.input.VmInputMapper
import com.aethervm.app.ui.theme.AetherColors

/**
 * Translucent collapsible on-screen desktop modifier & function key bar.
 * Sticky modifiers (Ctrl / Alt / Win / Shift) stay held until the next non-modifier key tap.
 */
@Composable
fun OnScreenKeyboardBar(
    onSendKey: (keysym: Int, down: Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    var ctrlHeld by remember { mutableStateOf(false) }
    var altHeld by remember { mutableStateOf(false) }
    var superHeld by remember { mutableStateOf(false) }
    var shiftHeld by remember { mutableStateOf(false) }
    var softText by remember { mutableStateOf("") }

    fun releaseStickyModifiers() {
        if (ctrlHeld) {
            onSendKey(VmInputMapper.KEY_CONTROL_L, false)
            ctrlHeld = false
        }
        if (altHeld) {
            onSendKey(VmInputMapper.KEY_ALT_L, false)
            altHeld = false
        }
        if (superHeld) {
            onSendKey(VmInputMapper.KEY_SUPER_L, false)
            superHeld = false
        }
        if (shiftHeld) {
            onSendKey(VmInputMapper.KEY_SHIFT_L, false)
            shiftHeld = false
        }
    }

    fun tapKey(keysym: Int) {
        onSendKey(keysym, true)
        onSendKey(keysym, false)
        releaseStickyModifiers()
    }

    fun sendSoftText() {
        val text = softText
        if (text.isEmpty()) return
        text.forEach { ch ->
            if (ch == '\n') {
                tapKey(VmInputMapper.KEY_RETURN)
            } else {
                VmInputMapper.mapAndroidKeyToKeysym(0, ch.code)?.let { sym ->
                    onSendKey(sym, true)
                    onSendKey(sym, false)
                }
            }
        }
        softText = ""
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = Color(0xFF0A0E14).copy(alpha = 0.86f),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, AetherColors.GlassBorder)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            // Row 1: Sticky modifiers + navigation keys
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                ModifierChip("Ctrl", ctrlHeld) {
                    ctrlHeld = !ctrlHeld
                    onSendKey(VmInputMapper.KEY_CONTROL_L, ctrlHeld)
                }
                ModifierChip("Alt", altHeld) {
                    altHeld = !altHeld
                    onSendKey(VmInputMapper.KEY_ALT_L, altHeld)
                }
                ModifierChip("Win", superHeld) {
                    superHeld = !superHeld
                    onSendKey(VmInputMapper.KEY_SUPER_L, superHeld)
                }
                ModifierChip("Shift", shiftHeld) {
                    shiftHeld = !shiftHeld
                    onSendKey(VmInputMapper.KEY_SHIFT_L, shiftHeld)
                }
                KeyTapChip("Esc") { tapKey(VmInputMapper.KEY_ESCAPE) }
                KeyTapChip("Tab") { tapKey(VmInputMapper.KEY_TAB) }
                KeyTapChip("Enter") { tapKey(VmInputMapper.KEY_RETURN) }
                KeyTapChip("Bksp") { tapKey(VmInputMapper.KEY_BACKSPACE) }
                KeyTapChip("Del") { tapKey(VmInputMapper.KEY_DELETE) }
                KeyTapChip("←") { tapKey(VmInputMapper.KEY_LEFT) }
                KeyTapChip("↑") { tapKey(VmInputMapper.KEY_UP) }
                KeyTapChip("↓") { tapKey(VmInputMapper.KEY_DOWN) }
                KeyTapChip("→") { tapKey(VmInputMapper.KEY_RIGHT) }
                KeyTapChip("Home") { tapKey(VmInputMapper.KEY_HOME) }
                KeyTapChip("End") { tapKey(VmInputMapper.KEY_END) }
                KeyTapChip("PgUp") { tapKey(VmInputMapper.KEY_PAGE_UP) }
                KeyTapChip("PgDn") { tapKey(VmInputMapper.KEY_PAGE_DOWN) }
            }

            // Row 2: F1-F12 function keys
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                for (i in 1..12) {
                    KeyTapChip("F$i") { tapKey(VmInputMapper.KEY_F1 + (i - 1)) }
                }
            }

            // Row 3: IME soft-text bridge for fast typing with the Android keyboard
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OutlinedTextField(
                    value = softText,
                    onValueChange = { softText = it },
                    placeholder = { Text("Type text via Android IME…", fontSize = 11.sp) },
                    singleLine = true,
                    shape = RoundedCornerShape(8.dp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { sendSoftText() }),
                    modifier = Modifier.weight(1f)
                )
                OutlinedButton(
                    onClick = { sendSoftText() },
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, AetherColors.AccentCyan.copy(alpha = 0.6f)),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = AetherColors.AccentCyan.copy(alpha = 0.16f),
                        contentColor = AetherColors.AccentCyan
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    Text("Send", fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                }
                Spacer(Modifier.size(0.dp))
            }
        }
    }
}

@Composable
private fun ModifierChip(label: String, active: Boolean, onToggle: () -> Unit) {
    OutlinedButton(
        onClick = onToggle,
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, if (active) AetherColors.AccentCyan else AetherColors.GlassBorder),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = if (active) AetherColors.AccentCyan.copy(alpha = 0.24f) else Color.Transparent,
            contentColor = if (active) AetherColors.AccentCyan else AetherColors.TextPrimary
        ),
        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp)
    ) {
        Text(text = label, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
    }
}

@Composable
private fun KeyTapChip(label: String, onTap: () -> Unit) {
    OutlinedButton(
        onClick = onTap,
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, AetherColors.GlassBorder),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = Color(0xFFFFFFFF).copy(alpha = 0.05f),
            contentColor = AetherColors.TextPrimary
        ),
        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp)
    ) {
        Text(text = label, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
    }
}
