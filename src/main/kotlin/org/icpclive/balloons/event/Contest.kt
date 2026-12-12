package org.icpclive.balloons.event

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import org.icpclive.cds.api.ContestInfo
import org.icpclive.cds.api.ContestStatus

@Serializable
data class Contest(
    val name: String,
    val teams: List<Team>,
    val problems: List<Problem>,
    val seats: List<Seat> = emptyList(),
    @Transient val started: Boolean = false,
    @Transient val loaded: Boolean = true,
) {
    val rowPriorities = seats.rowPriorities()

    constructor(contestInfo: ContestInfo) : this(
        name = contestInfo.name,
        started = contestInfo.status !is ContestStatus.BEFORE,
        // CLICS first emits a placeholder BEFORE, even on a restart during the contest.
        loaded =
            contestInfo.status !is ContestStatus.BEFORE || contestInfo.teams.isNotEmpty() ||
                contestInfo.problems.isNotEmpty() || (contestInfo.status as? ContestStatus.BEFORE)?.scheduledStartAt != null,
        teams = contestInfo.teams.values.filter { !it.isHidden }.map(::Team).sortedBy { it.displayName },
        problems = contestInfo.problems.map { (_, value) -> Problem(value) }.sortedBy { it.alias },
    )
}
