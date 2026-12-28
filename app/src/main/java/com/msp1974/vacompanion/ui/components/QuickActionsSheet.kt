package com.msp1974.vacompanion.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DoNotDisturbOn
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.MonitorHeart
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.msp1974.vacompanion.BuildConfig
import com.msp1974.vacompanion.wakeword.livekit.ShadowTrial
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun QuickActionsSheet(
    onDismiss: () -> Unit,
    onReload: () -> Unit,
    onOpenSettings: () -> Unit,
    isDiagnosticsEnabled: Boolean,
    onToggleDiagnostics: () -> Unit,
    isDNDEnabled: Boolean,
    onToggleDND: () -> Unit,
    isMicMuted: Boolean,
    onToggleMicMute: () -> Unit,
    sheetState: SheetState = rememberModalBottomSheetState(),
    trialConfig: com.msp1974.vacompanion.settings.APPConfig? = null,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        // The sheet lives in its own dialog window, which doesn't inherit the activity's
        // immersive flags: on some devices (e.g. Echo Show 5) the nav bar re-appears over the
        // sheet while reporting a zero inset. Hide it for the dialog window.
        val view = LocalView.current
        SideEffect {
            (view.parent as? DialogWindowProvider)?.window?.let { window ->
                WindowCompat.setDecorFitsSystemWindows(window, false)
                WindowInsetsControllerCompat(window, view).apply {
                    hide(WindowInsetsCompat.Type.navigationBars())
                    systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            }
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "Quick Actions",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(bottom = 16.dp)
            )
            if (trialConfig != null && com.msp1974.vacompanion.satellite.AttendedWake.available()) {
                AttendedControls(trialConfig)
            }
            if (BuildConfig.TEST_BUILD && BuildConfig.MODEL_SHADOW) {
                val state by ShadowTrial.state.collectAsState()
                var confirm by remember { mutableStateOf(false) }
                when (state) {
                    ShadowTrial.State.UNAVAILABLE -> Text("Wake comparison unavailable")
                    ShadowTrial.State.FINISHED -> Text("Wake comparison closed for this build")
                    ShadowTrial.State.STARTING, ShadowTrial.State.RUNNING -> {
                        val label = if (state == ShadowTrial.State.STARTING) "Starting" else "Running"
                        TextButton(onClick = { ShadowTrial.stopAttended() }) {
                            Text("$label · Stop wake comparison")
                        }
                    }
                    else -> {
                        if (state == ShadowTrial.State.WAIT) Text("Detectors busy. Try again when idle.")
                        TextButton(onClick = { confirm = true }) { Text("Compare wake detectors") }
                        if (confirm) VADialog(
                            onDismissRequest = { confirm = false },
                            onConfirmation = {
                                confirm = false
                                ShadowTrial.startAttended()
                            },
                            dialogTitle = "Start a local wake comparison?",
                            dialogText = "Start only if everyone nearby agrees and nobody is resting. " +
                                "Keep someone here for up to 10 minutes. The comparison saves no audio " +
                                "or voiceprints. Return to Quick Actions to stop early.",
                            confirmText = "Everyone agrees · Start",
                            dismissText = "Cancel"
                        )
                    }
                }
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(bottom = 32.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                maxItemsInEachRow = Int.MAX_VALUE
            ) {
                QuickActionButton(
                    icon = Icons.Default.Refresh,
                    label = "Reload",
                    onClick = {
                        onReload()
                        onDismiss()
                    }
                )
                QuickActionButton(
                    icon = Icons.Default.DoNotDisturbOn,
                    label = "DND",
                    isSelected = isDNDEnabled,
                    onClick = {
                        onToggleDND()
                    }
                )
                QuickActionButton(
                    icon = if (isMicMuted) Icons.Default.MicOff else Icons.Default.Mic,
                    label = "Mic Mute",
                    isSelected = isMicMuted,
                    onClick = {
                        onToggleMicMute()
                    }
                )
                QuickActionButton(
                    icon = Icons.Default.MonitorHeart,
                    label = "Diagnostics",
                    isSelected = isDiagnosticsEnabled,
                    onClick = {
                        onToggleDiagnostics()
                    }
                )
                QuickActionButton(
                    icon = Icons.Default.Settings,
                    label = "Menu",
                    onClick = {
                        onOpenSettings()
                        onDismiss()
                    }
                )
            }
        }
    }
}

@Composable
fun QuickActionButton(
    icon: ImageVector,
    label: String,
    isSelected: Boolean = false,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        modifier = Modifier.size(80.dp),
        shape = RoundedCornerShape(12.dp),
        color = if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        tonalElevation = 2.dp
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.padding(4.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                modifier = Modifier.size(24.dp),
                tint = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                color = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
