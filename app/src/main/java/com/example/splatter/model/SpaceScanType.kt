package com.example.splatter.model

/**
 * What the user is scanning in live Space mode. The type tunes depth range,
 * resolution, room splitting and ceiling requirements. All of them use the
 * same ARCore depth reconstruction core.
 */
enum class SpaceScanType(
    val id: String,
    val displayName: String,
    val shortName: String,
    val detail: String
) {
    SPACE(
        id = "SPACE",
        displayName = "Space Scan",
        shortName = "Space",
        detail = "A room or open area. Splits rooms when it finds doorways."
    ),
    ROOM(
        id = "ROOM",
        displayName = "Room Scan",
        shortName = "Room",
        detail = "One room, one measured plan. Best detail for a single room."
    ),
    MULTI_ROOM(
        id = "MULTI_ROOM",
        displayName = "Multi-Room Scan",
        shortName = "Multi-Room",
        detail = "Walk through open doors. Rooms stay aligned in one 3D space."
    ),
    OUTDOOR(
        id = "OUTDOOR",
        displayName = "Outdoor Scan",
        shortName = "Outdoor",
        detail = "Yard, garden or outside area. Roof and ceiling are optional."
    );

    companion object {
        fun fromId(id: String?): SpaceScanType =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: SPACE
    }
}
