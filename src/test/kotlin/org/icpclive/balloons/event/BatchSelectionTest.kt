package org.icpclive.balloons.event

import org.junit.jupiter.api.Test
import java.nio.file.Path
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

    private fun exampleQueue(places: List<String>): State {
        val seats = loadSeating(Path.of("release-archive/examples/seating.json")).withRows()
        val teams = seats.map { Team(it.place, it.place, it.place, it.hall) }
        val balloons = places.mapIndexed { i, place -> Balloon("run$i", false, place, "A", i.minutes) }
        return State(Contest("Finals", teams, emptyList(), seats), balloons.associateBy { it.runId })
    }

    @Test
    fun `start on a segment that can fill the batch even if the oldest run is elsewhere`() {
        val places = (100..104).map(Int::toString) + (110..119).map(Int::toString)
        val queue = exampleQueue(places)
        assertEquals((110..116).map(Int::toString), queue.selectBatch(7, null).map { it.teamId })
        assertEquals((100..104).map(Int::toString), queue.selectBatch(5, null).map { it.teamId })
        assertEquals((110..119).map(Int::toString) + "104", queue.selectBatch(11, null).map { it.teamId })
    }

    @Test
    fun `prefer the facing segment across the open aisle and leave back-to-back tables for last`() {
        // 510/610 are back to back. 410 faces 510, 420 faces a different segment across the same aisle.
        val queue = exampleQueue(listOf("510", "610", "420", "310", "419"))
        val carried = queue.balloons.getValue("run0").copy(takenBy = "alice", batchId = "batch")
        val inProgress = queue.copy(balloons = queue.balloons + (carried.runId to carried))
        assertEquals(listOf("419", "420"), inProgress.selectBatch(2, null, listOf(carried)).map { it.teamId })

        val noFacingRuns = exampleQueue(listOf("510", "610", "310"))
        assertEquals(listOf("510", "310", "610"), noFacingRuns.selectBatch(3, null).map { it.teamId })
    }

    @Test
    fun `start on facing segments if a single segment cannot fill the batch`() {
        val queue = exampleQueue(listOf("129", "119", "118", "117", "320", "321", "220", "221"))
        assertEquals(listOf("320", "321", "220", "221"), queue.selectBatch(4, null).map { it.teamId })
    }

    @Test
    fun `finish the segment then cross the horizontal aisle before the vertical aisle`() {
        val queue = exampleQueue(listOf("329", "319", "429", "229", "328"))
        val carried = queue.balloons.getValue("run0").copy(takenBy = "alice", batchId = "batch")
        val inProgress = queue.copy(balloons = queue.balloons + (carried.runId to carried))
        assertEquals(listOf("328", "229"), inProgress.selectBatch(2, null, listOf(carried)).map { it.teamId })
    }
}
