package com.msp1974.vacompanion.ui.components

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalView
import com.msp1974.vacompanion.satellite.AttendedWake
import com.msp1974.vacompanion.satellite.CueWindow
import com.msp1974.vacompanion.settings.APPConfig
import kotlinx.coroutines.delay

@Composable
internal fun AttendedControls(c: APPConfig) {
    val view = LocalView.current
    var confirm by remember(c) { mutableStateOf(false) }
    var running by remember(c) { mutableStateOf(false) }
    var message by remember(c) { mutableStateOf("") }
    var cue by remember(c) { mutableIntStateOf(0) }
    DisposableEffect(c) {
        onDispose { AttendedWake.stop() }
    }
    fun finish() {
        AttendedWake.stop()
        running = false
        message = "Check closed. Normal listening only."
    }
    if (running) {
        LaunchedEffect(c) {
            // Let the confirmation dialog return focus to this sheet.
            withFrameNanos { }
            delay(200)
            while (view.isShown && view.hasWindowFocus() && view.isAttachedToWindow) {
                cue = AttendedWake.display(c)
                if (cue == 0) break
                delay(150)
            }
            finish()
        }
        if (cue > 0) {
            Text("Call $cue of ${CueWindow.COUNT} · Say once now", style = MaterialTheme.typography.headlineMedium)
            LaunchedEffect(c, cue) {
                val displayed = cue
                withFrameNanos { }
                if (view.isShown && view.hasWindowFocus() && cue == displayed) {
                    AttendedWake.painted(c, displayed)
                }
            }
        } else {
            Text(if (cue < 0) "Wait · ${-cue} s" else "Get ready", style = MaterialTheme.typography.headlineMedium)
        }
        Text("Hey Jarvis, how many minutes are in two hours?")
        Button(onClick = { finish() }) { Text("Stop check") }
    } else {
        if (message.isNotEmpty()) Text(message)
        TextButton(onClick = { confirm = true }) { Text("Living room · Check quieter calls") }
        if (confirm) VADialog(
            onDismissRequest = { confirm = false },
            onConfirmation = {
                confirm = false
                if (AttendedWake.begin(c)) running = true
                else message = "Unavailable. Check the room, safety settings and prior use."
            },
            dialogTitle = "Try ten quieter calls?",
            dialogText = "Start only after counting ten normal calls. Everyone nearby must agree " +
                "and be awake. Confirm the room is quiet, recording is off and media is paused. " +
                "Stay here for three minutes. Say the question once per cue. Stop if another room " +
                "answers or Jarvis wakes on its own. Closing this sheet ends the check.",
            confirmText = "Confirmed · Start",
            dismissText = "Cancel"
        )
    }
}
