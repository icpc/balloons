package org.icpclive.balloons.event

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import org.icpclive.balloons.inflation.InflationPalette
import org.icpclive.cds.api.ContestInfo
import org.icpclive.cds.api.ContestStatus

@Serializable
data class BalloonColor(
    val hex: String,
    val ru: String,
    val en: String,
    val problems: List<String>,
)

@Serializable
data class Contest(
    val name: String,
    val teams: List<Team>,
    val problems: List<Problem>,
    val seats: List<Seat> = emptyList(),
    @Transient val started: Boolean = false,
    @Transient val loaded: Boolean = true,
    val balloonColors: List<BalloonColor> = emptyList(),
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

    fun withBalloonColors(palette: InflationPalette): Contest {
        val aliases =
            problems.mapNotNull { problem -> palette.key(problem.color)?.let { it to problem.alias } }
                .groupBy({ it.first }, { it.second })
        val colors =
            (aliases.keys + palette.colors.keys).map { hex ->
                val label = palette.label(hex)
                BalloonColor(hex, label.ru, label.en, aliases[hex].orEmpty())
            }
        return copy(balloonColors = colors)
    }
}
