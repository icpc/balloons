package org.icpclive.balloons.event

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

class BatchSelectionTest {
    @Test
    fun `oldest mapped run anchors the batch then distance color and time decide`() {
        val seats =
            listOf(
                Seat("anchor", 0.0, 0.0),
                Seat("far", 90.0, 0.0),
                Seat("right", 1.0, 0.0),
                Seat("left", -1.0, 0.0),
                Seat("other", 0.0, 0.0, "annex"),
            )
        val teams = seats.map { Team(it.place, it.place, it.place, it.hall) }
        val problems = listOf(Problem("A", "A", "A", "#fff"), Problem("B", "B", "B", "#FFF"), Problem("C", "C", "C", "#000"))
        val contest = Contest("Finals", teams, problems, seats)
        val runs =
            listOf(
                "unmapped" to "A",
                "anchor" to "A",
                "other" to "A",
                "far" to "A",
                "right" to "C",
                "left" to "B",
                "left" to "A",
            ).mapIndexed { i, (team, problem) -> Balloon(i.toString(), false, team, problem, i.minutes) }
        val state = State(contest, runs.associateBy { it.runId })
        assertEquals(listOf("1", "5", "6", "4"), state.selectBatch(4, null).map { it.runId })
        assertEquals(listOf("2"), state.selectBatch(10, "annex").map { it.runId })
    }
}
