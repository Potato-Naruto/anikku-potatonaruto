package eu.kanade.tachiyomi.data.track.simkl

import eu.kanade.tachiyomi.data.database.models.Track

fun Track.toSimklStatus() = when (status) {
    Simkl.WATCHING -> "watching"
    Simkl.COMPLETED -> "completed"
    Simkl.ON_HOLD -> "hold"
    // "notinteresting" is the legacy spelling used by old client_ids; new apps must send "dropped".
    Simkl.NOT_INTERESTING -> "dropped"
    Simkl.PLAN_TO_WATCH -> "plantowatch"
    else -> throw NotImplementedError("Unknown status: $status")
}

fun toTrackStatus(status: String) = when (status) {
    "watching" -> Simkl.WATCHING
    "completed" -> Simkl.COMPLETED
    "hold" -> Simkl.ON_HOLD
    "dropped", "notinteresting" -> Simkl.NOT_INTERESTING
    "plantowatch" -> Simkl.PLAN_TO_WATCH
    else -> throw NotImplementedError("Unknown status: $status")
}
