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
        val contest = Contest("Finals", teams, problems, seats.withRows())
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

    @Test
    fun `finish each continuous row before switching even with empty tables and closer runs across the aisle`() {
        val seats =
            listOf(
                Seat("start", 10.0, 0.0),
                Seat("across aisle", 18.0, 0.0),
                Seat("empty", 12.0, 0.0),
                Seat("end", 14.0, 0.0),
                Seat("below", 10.0, 0.5),
                Seat("middle", 12.0, 0.5),
                Seat("corner", 14.0, 0.5),
                Seat("last", 16.0, 0.5),
            )
        val teams = seats.map { Team(it.place, it.place, it.place, it.hall) }
        val contest = Contest("Finals", teams, emptyList(), seats.withRows())
        val runs =
            listOf("start", "below", "across aisle", "end", "last").mapIndexed { index, place ->
                Balloon(place, false, place, "A", index.minutes)
            }
        val state = State(contest, runs.associateBy { it.runId })
        assertEquals(listOf("start", "end"), state.selectBatch(2, null).map { it.runId })
        assertEquals(listOf("start", "end", "below", "last", "across aisle"), state.selectBatch(8, null).map { it.runId })

        val carried = runs.first().copy(takenBy = "alice", batchId = "batch")
        val inProgress = state.copy(balloons = state.balloons + (carried.runId to carried))
        assertEquals(listOf("end"), inProgress.selectBatch(1, null, listOf(carried)).map { it.runId })
    }
}
