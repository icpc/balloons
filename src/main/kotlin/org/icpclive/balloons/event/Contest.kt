package org.icpclive.balloons.event

import kotlinx.serialization.Serializable
import org.icpclive.cds.api.ContestInfo

@Serializable
data class Contest(
    val name: String,
    val teams: List<Team>,
    val problems: List<Problem>,
    val seats: List<Seat> = emptyList(),
) {
    val rowPriorities = seats.rowPriorities()

    constructor(contestInfo: ContestInfo) : this(
        name = contestInfo.name,
        teams = contestInfo.teams.values.filter { !it.isHidden }.map(::Team).sortedBy { it.displayName },
        problems = contestInfo.problems.map { (_, value) -> Problem(value) }.sortedBy { it.alias },
    )
}
