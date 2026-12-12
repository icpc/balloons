package org.icpclive.balloons.event

import kotlinx.serialization.Serializable

@Serializable
data class State(
    val contest: Contest,
    val balloons: Map<String, Balloon>,
) {
    // Replays and some feeds have no explicit start event.
    val hasStarted: Boolean get() = contest.started || balloons.isNotEmpty()
}
