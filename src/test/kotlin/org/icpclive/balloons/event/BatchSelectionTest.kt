package org.icpclive.balloons.event

import org.icpclive.balloons.inflation.DeliveryStock
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

class BatchSelectionTest {
    @Test
    fun `oldest mapped run anchors the batch then distance color and time decide`() {
        val seats =
            listOf(
                Seat("anchor", 0.0, 0.0, "spb"),
                Seat("far", 90.0, 0.0, "spb"),
                Seat("right", 1.0, 0.0, "spb"),
                Seat("left", -1.0, 0.0, "spb"),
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
        assertEquals(listOf("1", "5", "6", "4"), state.selectBatch(4, "spb").map { it.runId })
        assertEquals(listOf("2"), state.selectBatch(10, "annex").map { it.runId })
    }

    @Test
    fun `finish each continuous row before switching even with empty tables and closer runs across the aisle`() {
        val seats =
            listOf(
                Seat("start", 10.0, 0.0, "spb"),
                Seat("across aisle", 18.0, 0.0, "spb"),
                Seat("empty", 12.0, 0.0, "spb"),
                Seat("end", 14.0, 0.0, "spb"),
                Seat("below", 10.0, 0.5, "spb"),
                Seat("middle", 12.0, 0.5, "spb"),
                Seat("corner", 14.0, 0.5, "spb"),
                Seat("last", 16.0, 0.5, "spb"),
            )
        val teams = seats.map { Team(it.place, it.place, it.place, it.hall) }
        val contest = Contest("Finals", teams, emptyList(), seats.withRows())
        val runs =
            listOf("start", "below", "across aisle", "end", "last").mapIndexed { index, place ->
                Balloon(place, false, place, "A", index.minutes)
            }
        val state = State(contest, runs.associateBy { it.runId })
        assertEquals(listOf("start", "end"), state.selectBatch(2, "spb").map { it.runId })
        assertEquals(listOf("start", "end", "below", "last", "across aisle"), state.selectBatch(8, "spb").map { it.runId })

        val carried = runs.first().copy(takenBy = "alice", batchId = "batch")
        val inProgress = state.copy(balloons = state.balloons + (carried.runId to carried))
        assertEquals(listOf("end"), inProgress.selectBatch(1, "spb", listOf(carried)).map { it.runId })
    }

    private fun exampleQueue(
        places: List<String>,
        problemIds: List<String> = List(places.size) { "A" },
    ): State {
        val seats = loadSeating(Path.of("release-archive/examples/seating.json")).withRows()
        val teams = seats.map { Team(it.place, it.place, it.place, it.hall) }
        val balloons = places.mapIndexed { i, place -> Balloon("run$i", false, place, problemIds[i], i.minutes) }
        return State(Contest("Finals", teams, emptyList(), seats), balloons.associateBy { it.runId })
    }

    private fun stock(
        red: Long = 0,
        blue: Long = 0,
        green: Long = 0,
        queue: List<String> = emptyList(),
    ) = DeliveryStock(
        free = mapOf("red" to red, "blue" to blue, "green" to green),
        queueRank = queue.withIndex().associate { it.value to it.index },
        problemColors = mapOf("R" to "red", "R2" to "red", "B" to "blue", "G" to "green"),
    )

    @Test
    fun `each pick spends one physical balloon and ties follow the inflation queue within the row`() {
        val state = exampleQueue((110..117).map(Int::toString), listOf("B", "R", "R2", "B", "G", "R", "G", "X"))
        val stock = stock(red = 3, blue = 2, green = 1, queue = listOf("blue", "green", "red"))
        assertEquals(BatchAvailability("spb", 6), state.batchAvailability("spb", stock))
        assertEquals(
            listOf("111", "110", "112", "113", "114", "115"),
            state.selectBatch(20, "spb", stock = stock).map { it.teamId },
        )
    }

    @Test
    fun `segment capacity uses available units across all requests for a color`() {
        val state = exampleQueue(listOf("100", "101", "102", "110", "111", "112"), listOf("R", "R2", "R", "B", "G", "G"))
        val stock = stock(red = 1, blue = 1, green = 2)
        assertEquals(listOf("100"), state.selectBatch(1, "spb", stock = stock).map { it.teamId })
        assertEquals(listOf("111", "110", "112"), state.selectBatch(3, "spb", stock = stock).map { it.teamId })
    }

    @Test
    fun `facing segments share one color quota when estimating whether a route will fit`() {
        val places = listOf("510", "511", "410", "411", "320", "321", "220", "221")
        val state = exampleQueue(places, listOf("R", "R", "R", "R", "B", "B", "G", "G"))
        val stock = stock(red = 2, blue = 2, green = 2)
        assertEquals(listOf("320", "321", "220", "221"), state.selectBatch(4, "spb", stock = stock).map { it.teamId })
    }

    @Test
    fun `extension picks the nearest eligible segment before comparing stock inside it`() {
        val seats =
            listOf(
                Seat("start", 20.0, 0.0, "spb"),
                Seat("far", 40.0, 0.0, "spb"),
                Seat("left", 10.0, 0.0, "spb"),
                Seat("near", 11.0, 0.0, "spb"),
            )
        val teams = seats.map { Team(it.place, it.place, it.place, it.hall) }
        val problems = listOf("X", "B", "G", "R")
        val balloons = seats.mapIndexed { i, seat -> Balloon(seat.place, false, seat.place, problems[i], i.minutes) }
        val carried = balloons.first().copy(takenBy = "alice", batchId = "batch")
        val state = State(Contest("Finals", teams, emptyList(), seats.withRows()), (balloons + carried).associateBy { it.runId })
        val stock = stock(blue = 10, green = 3, red = 1)
        assertEquals(listOf("left", "near"), state.selectBatch(2, "spb", listOf(carried), stock).map { it.teamId })
    }

    @Test
    fun `automatic selection requires one hall and never extends a route into another hall`() {
        val base = exampleQueue(listOf("100", "101"), listOf("X", "R"))
        val seat = Seat("annex", 0.0, 0.0, "annex")
        val team = Team("annex", "annex", "annex", "annex")
        val contest = base.contest.copy(teams = base.contest.teams + team, seats = (base.contest.seats + seat).withRows())
        val other = Balloon("other", false, "annex", "X", 2.minutes)
        val state = State(contest, base.balloons + (other.runId to other))
        assertEquals(BatchAvailability("annex", 1), state.batchAvailability("annex", stock()))
        assertEquals(listOf(other), state.selectBatch(5, "annex", stock = stock()))
        assertEquals(emptyList(), state.selectBatch(5, "annex", listOf(base.balloons.values.first())))
        assertEquals(emptyList(), state.selectBatch(5, "spb", listOf(other)))
        assertEquals(emptyList(), state.selectBatch(5, ""))
        assertEquals(BatchAvailability("spb", 0), state.batchAvailability("spb", stock()))
        assertEquals(emptyList(), state.selectBatch(5, "spb", stock = stock()))
        assertEquals(BatchAvailability("spb", 1), state.batchAvailability("spb", stock(red = 2)))
        assertEquals(BatchAvailability("spb", 2), state.batchAvailability("spb"))
    }

    @Test
    fun `start on a segment that can fill the batch even if the oldest run is elsewhere`() {
        val places = (100..104).map(Int::toString) + (110..119).map(Int::toString)
        val queue = exampleQueue(places)
        assertEquals((110..116).map(Int::toString), queue.selectBatch(7, "spb").map { it.teamId })
        assertEquals((100..104).map(Int::toString), queue.selectBatch(5, "spb").map { it.teamId })
        assertEquals((110..119).map(Int::toString) + "104", queue.selectBatch(11, "spb").map { it.teamId })
    }

    @Test
    fun `prefer the facing segment across the open aisle and leave back-to-back tables for last`() {
        // 510/610 are back to back. 410 faces 510, 420 faces a different segment across the same aisle.
        val queue = exampleQueue(listOf("510", "610", "420", "310", "419"))
        val carried = queue.balloons.getValue("run0").copy(takenBy = "alice", batchId = "batch")
        val inProgress = queue.copy(balloons = queue.balloons + (carried.runId to carried))
        assertEquals(listOf("419", "420"), inProgress.selectBatch(2, "spb", listOf(carried)).map { it.teamId })

        val noFacingRuns = exampleQueue(listOf("510", "610", "310"))
        assertEquals(listOf("510", "310", "610"), noFacingRuns.selectBatch(3, "spb").map { it.teamId })
    }

    @Test
    fun `start on facing segments if a single segment cannot fill the batch`() {
        val queue = exampleQueue(listOf("129", "119", "118", "117", "320", "321", "220", "221"))
        assertEquals(listOf("320", "321", "220", "221"), queue.selectBatch(4, "spb").map { it.teamId })
    }

    @Test
    fun `finish the segment then cross the horizontal aisle before the vertical aisle`() {
        val queue = exampleQueue(listOf("329", "319", "429", "229", "328"))
        val carried = queue.balloons.getValue("run0").copy(takenBy = "alice", batchId = "batch")
        val inProgress = queue.copy(balloons = queue.balloons + (carried.runId to carried))
        assertEquals(listOf("328", "229"), inProgress.selectBatch(2, "spb", listOf(carried)).map { it.teamId })
    }
}
