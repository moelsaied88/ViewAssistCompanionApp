package com.msp1974.vacompanion.ui.layouts.config

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.msp1974.vacompanion.ui.VAViewModel
import com.msp1974.vacompanion.utils.Event
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import kotlin.math.roundToInt

// Only the local action passes this exact event instance to the open settings screen.
internal val OPEN_ROOM_PROFILES = Event("openRoomProfiles", false, true)
internal fun openRoomProfiles(vm: VAViewModel) =
    vm.config.eventBroadcaster.notifyEvent(OPEN_ROOM_PROFILES)

private fun JSONObject.profileValues(): ProfileValues =
    ProfileValues.parse(keys().asSequence().associateWith { get(it) })

private suspend fun request(
    vm: VAViewModel,
    room: ProfileRoom,
    previous: RoomProfile? = null,
    save: ProfileValues? = null,
): RoomProfile {
    if (previous == null) require(save == null)
    else require(previous.room == room && previous.editable)
    val op = if (previous == null) "get" else if (save == null) "reset" else "save"
    val payload = JSONObject().put("room", room.id).put("op", op)
    if (previous != null) payload.put("revision", previous.revision)
    if (save != null) payload.put("values", JSONObject(save.fields()))
    val result = profileRequest(vm, payload)
    currentCoroutineContext().ensureActive()
    require(!result.has("error") && result.get("room") == room.id)
    val active = result.get("active")
    val profile = RoomProfile(
        room, result.get("revision") as String,
        result.getJSONObject("values").profileValues(),
        result.getJSONObject("defaults").profileValues(),
        result.get("custom") as Boolean,
        if (active === JSONObject.NULL) null else (active as Number).let {
            require(it.toDouble() == it.toInt().toDouble())
            it.toInt()
        },
        result.opt("can_edit") == true,
    )
    previous?.verifyWrite(profile, save)
    return profile
}

@Composable
internal fun RoomProfiles(vm: VAViewModel, close: () -> Unit) {
    var selected by remember { mutableStateOf<ProfileRoom?>(null) }
    var writing by remember { mutableStateOf(false) }
    Dialog(
        onDismissRequest = { if (!writing) close() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(shape = MaterialTheme.shapes.extraLarge,
            modifier = Modifier.padding(16.dp).widthIn(max = 520.dp).fillMaxWidth()) {
            // Changing rooms disposes the request scope, scroll position and draft together.
            key(selected) {
                val room = selected
                Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(room?.title ?: "Room profiles", style = MaterialTheme.typography.headlineSmall,
                        modifier = Modifier.semantics { heading() })
                    if (room == null) {
                        Text("Choose a room to load its wake scores from Home Assistant.")
                        ProfileRoom.entries.forEach { choice ->
                            OutlinedButton(onClick = { selected = choice }, modifier = Modifier.fillMaxWidth()) {
                                Text(choice.title)
                            }
                        }
                        TextButton(onClick = close, modifier = Modifier.align(Alignment.End)) { Text("Cancel") }
                    } else {
                        ProfileEditor(vm, room, writing, { writing = it }, { selected = null }, close)
                    }
                }
            }
        }
    }
}

@Composable
private fun ProfileEditor(
    vm: VAViewModel, room: ProfileRoom, writing: Boolean, setWriting: (Boolean) -> Unit,
    back: () -> Unit, close: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var loaded by remember { mutableStateOf<RoomProfile?>(null) }
    var draft by remember { mutableStateOf<ProfileValues?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var confirmReset by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf(false) }

    LaunchedEffect(reload) {
        error = null
        try {
            val response = request(vm, room)
            loaded = response
            draft = response.values
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            error = "Couldn’t load this room. Check the Home Assistant connection."
        }
    }

    fun write(values: ProfileValues?) {
        val previous = loaded ?: return
        if (pending || !previous.editable || error != null) return
        pending = true
        setWriting(true)
        confirmReset = false
        notice = null
        scope.launch {
            try {
                val response = request(vm, room, previous, values)
                loaded = response
                draft = response.values
                notice = if (values == null) "Home Assistant confirmed the room defaults."
                         else "Home Assistant confirmed the saved profile."
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                loaded = null
                draft = null
                error = "Couldn’t confirm the change. Reload to check what Home Assistant saved."
            } finally {
                pending = false
                setWriting(false)
            }
        }
    }

    val profile = loaded
    val edit = draft
    val problem = error
    if (problem != null) {
        Text(problem, color = MaterialTheme.colorScheme.error, modifier = statusModifier())
        OutlinedButton(onClick = { reload++ }) { Text("Reload") }
    } else if (profile == null || edit == null) {
        Text("Loading profile…", modifier = statusModifier())
        LinearProgressIndicator(Modifier.fillMaxWidth())
    } else {
        val editable = !pending && !writing && profile.editable
        Text(if (profile.custom) "Custom profile" else "Room defaults",
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        Text("Reported wake threshold  ${profile.active?.let(::profileScore) ?: "Unavailable"}",
            style = MaterialTheme.typography.bodyMedium)
        Text("The reported value can lag a save until the next room event. Reload to check it.",
            style = MaterialTheme.typography.bodySmall)
        if (!profile.canEdit) {
            Text("Read only. A Home Assistant administrator with room access can save or reset.",
                modifier = statusModifier())
        } else {
            Text("Administrator session. Keep shared Portals signed in as regular users.",
                style = MaterialTheme.typography.bodySmall)
        }
        if (profile.custom) {
            Text("Automatic recovery is paused for ${room.title} while this profile is custom.",
                color = MaterialTheme.colorScheme.error, modifier = statusModifier())
        }
        fun change(next: ProfileValues) {
            if (editable) {
                draft = next
                notice = null
            }
        }
        if (profile.active == null) {
            Text("Editing is unavailable until Home Assistant reports a wake threshold.", modifier = statusModifier())
        }
        OutlinedButton(enabled = !writing && edit == profile.values, onClick = {
            loaded = null
            draft = null
            notice = null
            reload++
        }) { Text("Reload") }
        ScoreRow("Quiet", edit.quiet, 50, editable) { change(edit.copy(quiet = it)) }
        ScoreRow("TV", edit.tv, 50, editable) { change(edit.copy(tv = it)) }
        ScoreRow("Music", edit.music, 70, editable) { change(edit.copy(music = it)) }
        HorizontalDivider()
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Use a separate score when vacant", modifier = Modifier.weight(1f))
            Switch(checked = edit.occupancy, onCheckedChange = { change(edit.copy(occupancy = it)) },
                enabled = editable, modifier = Modifier.semantics { contentDescription = "Use vacant score" })
        }
        ScoreRow("Vacant", edit.vacant, 70, edit.occupancy && editable) { change(edit.copy(vacant = it)) }
        ProfileSlider("Delay before vacant", "${edit.hold} s", edit.hold, 30, 900, 30,
            edit.occupancy && editable) { change(edit.copy(hold = it)) }
        val lower = profile.lowerScores(edit)
        if (lower.isNotEmpty()) {
            Text("${lower.joinToString(", ")} below room defaults. TV, music or nearby voices may wake Jarvis by mistake.",
                color = MaterialTheme.colorScheme.error, modifier = statusModifier())
        }
        Text("Saving pauses automatic recovery in this room and baseline comparisons in all rooms. Reset restores eligibility after the usual checks.",
            style = MaterialTheme.typography.bodySmall)
        if (writing) Text("Waiting for Home Assistant…", modifier = statusModifier())
        notice?.let { Text(it, modifier = statusModifier()) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            TextButton(enabled = editable && profile.custom, onClick = { confirmReset = true }) {
                Text("Reset room")
            }
            Button(enabled = editable && edit != profile.values, onClick = { write(edit) }) { Text("Save") }
        }
        if (confirmReset && editable && profile.custom) {
            AlertDialog(onDismissRequest = { confirmReset = false },
                title = { Text("Reset ${room.title}?") },
                text = { Text("Restore this room’s defaults and discard unsaved edits. Recovery checks need at least 90 seconds after reset.") },
                confirmButton = { TextButton(onClick = { write(null) }) { Text("Reset room") } },
                dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("Cancel") } })
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(enabled = !writing, onClick = back) { Text("Other rooms") }
        TextButton(enabled = !writing, onClick = close) {
            Text(if (profile != null && edit == profile.values) "Close" else "Cancel")
        }
    }
}

private fun statusModifier() = Modifier.semantics { liveRegion = LiveRegionMode.Polite }

@Composable
private fun ScoreRow(label: String, value: Int, minimum: Int, enabled: Boolean, change: (Int) -> Unit) =
    ProfileSlider(label, profileScore(value), value, minimum, 100, 1, enabled, change)

@Composable
private fun ProfileSlider(
    label: String, display: String, value: Int, min: Int, max: Int, step: Int,
    enabled: Boolean, change: (Int) -> Unit,
) {
    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, modifier = Modifier.weight(1f))
            Text(display, style = MaterialTheme.typography.titleMedium)
        }
        val positions = (max - min) / step
        Slider(value = ((value - min) / step).toFloat(),
            onValueChange = { change(min + it.roundToInt().coerceIn(0, positions) * step) },
            valueRange = 0f..positions.toFloat(), steps = positions - 1, enabled = enabled,
            modifier = Modifier.fillMaxWidth().semantics {
                contentDescription = label
                stateDescription = display
            })
    }
}
