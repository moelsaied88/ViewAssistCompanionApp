package com.msp1974.vacompanion.settings

import android.content.SharedPreferences

/** Only the Configuration screen can edit this private, device-local preference file. */
class VoiceTuningStore(
    private val prefs: SharedPreferences,
    private val notifyChanged: () -> Unit,
) {
    @Volatile var current = VoiceTuning(prefs.all)
        private set

    @Synchronized fun set(control: VoiceControl, value: Int) {
        if (!control.accepts(value) || current[control] == value) return
        val edit = prefs.edit()
        if (value == control.initial) edit.remove(control.key) else edit.putInt(control.key, value)
        save(edit)
    }

    @Synchronized fun reset() {
        val edit = prefs.edit()
        VoiceControl.entries.forEach { edit.remove(it.key) }
        save(edit)
    }

    private fun save(edit: SharedPreferences.Editor) {
        edit.apply()
        current = VoiceTuning(prefs.all, current.revision + 1)
        notifyChanged()
    }
}
