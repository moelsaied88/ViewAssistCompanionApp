package com.msp1974.vacompanion.ui.layouts.config

internal enum class ProfileRoom(val id: String, val title: String) {
    KITCHEN("kitchen", "Kitchen"),
    LIVING("living_room", "Living room"),
    BEDROOM("bedroom", "Bedroom"),
}

// Keep hundredths as integers, including during slider edits and readback.
internal fun profileScore(value: Int): String {
    require(value in 0..100)
    return "${value / 100}.${(value % 100).toString().padStart(2, '0')}"
}

internal data class ProfileValues(
    val quiet: Int,
    val tv: Int,
    val music: Int,
    val vacant: Int,
    val occupancy: Boolean,
    val hold: Int,
) {
    init {
        require(quiet in 50..100 && tv in 50..100)
        require(music in 70..100 && vacant in 70..100)
        require(hold in 30..900 && hold % 30 == 0)
    }

    fun fields(): Map<String, Any> = mapOf(
        "quiet" to quiet, "tv" to tv, "music" to music, "vacant" to vacant,
        "occupancy" to occupancy, "hold" to hold,
    )

    companion object {
        fun parse(fields: Map<String, Any>): ProfileValues {
            require(fields.size == 6)
            return ProfileValues(
                fields.getValue("quiet") as Int, fields.getValue("tv") as Int,
                fields.getValue("music") as Int, fields.getValue("vacant") as Int,
                fields.getValue("occupancy") as Boolean, fields.getValue("hold") as Int,
            )
        }
    }
}

internal data class RoomProfile(
    val room: ProfileRoom,
    val revision: String,
    val values: ProfileValues,
    val defaults: ProfileValues,
    val custom: Boolean,
    val active: Int?,
    val canEdit: Boolean,
) {
    init {
        require(revision.isNotBlank())
        require(active == null || active in 0..100)
    }

    val editable: Boolean get() = canEdit && active != null

    fun lowerScores(draft: ProfileValues): List<String> = buildList {
        if (draft.quiet < defaults.quiet) add("Quiet")
        if (draft.tv < defaults.tv) add("TV")
        if (draft.music < defaults.music) add("Music")
        if (draft.occupancy && draft.vacant < defaults.vacant) add("Vacant")
    }

    // A reset follows the room defaults again. A changed default during the
    // request requires a reload. The last active reading can lag either write.
    fun verifyWrite(returned: RoomProfile, saved: ProfileValues?) {
        require(editable && returned.room == room && returned.revision != revision)
        require(returned.defaults == defaults && returned.custom == (saved != null))
        require(returned.values == (saved ?: defaults))
    }
}
