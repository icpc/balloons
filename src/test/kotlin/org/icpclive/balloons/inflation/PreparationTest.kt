package org.icpclive.balloons.inflation

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.icpclive.balloons.FakeCds
import org.icpclive.balloons.TestDatabase
import org.icpclive.balloons.db.DatabaseConfig
import org.icpclive.balloons.event.Balloon
import org.icpclive.balloons.event.Contest
import org.icpclive.balloons.event.EventStream
import org.icpclive.balloons.event.Problem
import org.icpclive.balloons.event.State
import org.icpclive.balloons.event.Team
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class PreparationTest {
    @TempDir
    lateinit var directory: Path
    private val database by lazy { TestDatabase(directory).module }
    private val repository get() = database.inflationRepository
    private val palette = InflationPalette.load()
    private val red = palette.key("#FE0000")!!
    private val blue = palette.key("#1E00FE")!!
    private var state = State(Contest("practice", emptyList(), emptyList()), emptyMap())

    private fun plan(
        targets: Map<String, Int>,
        revision: Long = 0L,
    ) = InflationCommand("prepare", targets = targets, revision = revision)

    private suspend fun send(
        command: InflationCommand = InflationCommand("sync"),
        station: String = "one",
    ) = repository.apply(station, command, palette) { state }

    private fun InflationView.redRow() = colors.single { it.color == red }

    private fun solves(count: Int): State {
        val teams = (1..count).map { Team("spb$it", "$it", "Team $it", "spb") }
        val contest = Contest("practice", teams, listOf(Problem("A", "A", "A", "#FE0000")), started = state.contest.started)
        val runs = teams.mapIndexed { i, t -> Balloon(t.id, false, t.id, "A", i.seconds) }
        return State(contest, runs.associateBy { it.runId })
    }

    @Test
    fun `two stations share the deficit and only finished balloons become available`() =
        runBlocking {
            val stock = send(InflationCommand("stock", color = red, expected = 0, quantity = 7))
            val first = send(plan(mapOf("#FE0000FF" to 27), stock.revision))
            assertTrue(first.preparing)
            assertFalse(first.paused)
            assertEquals(27, first.redRow().target)
            assertEquals(5, first.redRow().remaining)
            val a = first.active.single()
            assertTrue(a.preparation)
            assertEquals(15, a.planned)
            val second = send(InflationCommand("resume"), "two")
            val b = second.active.single { it.station == second.number }
            assertEquals(5, b.planned)
            assertEquals(0, second.redRow().remaining)
            assertEquals(7L, repository.deliveryStock(state, palette).free[red])

            val partial = send(InflationCommand("finish", batchId = a.id, quantity = 9))
            val last = partial.active.single { it.station == first.number }
            assertEquals(6, last.planned)
            val restarted = InflationRepository(DatabaseConfig(directory.resolve("h2")))
            val restored = restarted.apply("two", InflationCommand("sync"), palette) { state }
            assertTrue(restored.preparing)
            assertEquals(27, restored.redRow().target)
            assertEquals(setOf(b, last), restored.active.toSet())
            assertEquals(16L, restored.redRow().free)
            send(InflationCommand("finish", batchId = b.id), "two")
            val ready = send(InflationCommand("finish", batchId = last.id))
            assertTrue(ready.active.isEmpty())
            assertEquals(27L, ready.redRow().free)

            val loss = InflationCommand("loss", color = red, quantity = 1, expected = 0, operationId = UUID.randomUUID().toString())
            val replacement = send(loss)
            assertEquals(26L, replacement.redRow().free)
            assertEquals(1, replacement.active.single().planned)
        }

    @Test
    fun `only one simultaneous plan edit succeeds and stale changes cannot stop it`() =
        runBlocking {
            val attempts =
                listOf(red, blue).map { color ->
                    async { runCatching { send(plan(mapOf(color to 5)), color) } }
                }.awaitAll()
            val winner = attempts.single { it.isSuccess }.getOrThrow()
            assertTrue(attempts.single { it.isFailure }.exceptionOrNull() is StationConflict)
            assertEquals(1L, winner.revision)
            assertFailsWith<StationConflict> { send(InflationCommand("endPreparation", revision = 0L)) }
            val current = send()
            assertEquals(winner.active, current.active)
            assertEquals(winner.active.single().color, current.colors.single { it.target == 5 }.color)
        }

    @Test
    fun `invalid plans leave no partial writes and new plans replace omitted colors`() =
        runBlocking {
            val invalid = listOf(emptyMap(), mapOf(red to 0), mapOf(red to 2, blue to -1), mapOf(red to 1, "#FE0000" to 2))
            for (targets in invalid) assertFailsWith<IllegalArgumentException> { send(plan(targets)) }
            assertFalse(send().preparing)
            val stock = send(InflationCommand("stock", color = red, quantity = 3, expected = 0))
            val first = send(plan(mapOf(red to 2), stock.revision))
            assertTrue(first.active.isEmpty())
            val changed = send(plan(mapOf(blue to 1), first.revision))
            assertEquals(0, changed.redRow().target)
            assertEquals(3L, changed.redRow().free)
            assertEquals(blue, changed.active.single().color)
        }

    @Test
    fun `ending a plan preserves work in hand and only real demand can trigger another batch`() =
        runBlocking {
            val first = send(plan(mapOf(red to 50)))
            val batch = first.active.single()
            val ended = send(InflationCommand("endPreparation", revision = first.revision), "two")
            assertFalse(ended.preparing)
            assertEquals(0, ended.redRow().target)
            assertEquals(batch, ended.active.single())
            val done = send(InflationCommand("finish", batchId = batch.id, quantity = 3))
            assertTrue(done.active.isEmpty())
            state = solves(2)
            assertTrue(send().active.isEmpty())
            state = solves(5)
            val live = send().active.single()
            assertFalse(live.preparation)
            assertEquals(2, live.planned)
        }

    @Test
    fun `a saved plan waits for the feed to load before assigning more work or accepting edits`() =
        runBlocking {
            send(InflationCommand("resume"), "two")
            val first = send(plan(mapOf(red to 20)))
            state = state.copy(contest = state.contest.copy(loaded = false))
            val waiting = send(station = "two")
            assertTrue(waiting.preparing)
            assertEquals(first.active, waiting.active)
            assertFailsWith<StationConflict> { send(plan(mapOf(blue to 9), first.revision), "two") }
            state = state.copy(contest = state.contest.copy(loaded = true))
            val resumed = send(station = "two")
            val batch = resumed.active.single { it.station == resumed.number }
            assertEquals(red, batch.color)
            assertEquals(5, batch.planned)
            assertEquals(first.revision, resumed.revision)
        }

    @Test
    fun `CDS start closes preparation durably even when all stations are offline`() =
        runBlocking {
            val first = send(plan(mapOf(red to 20)))
            val cds = FakeCds()
            val stream = EventStream(database.balloonRepository, cds.flow.take(1), inflation = repository, palette = palette)
            cds.contest()
            withTimeout(10.seconds) { stream.consumeCds() }
            assertTrue(stream.snapshot().contest.started)

            val restarted = InflationRepository(DatabaseConfig(directory.resolve("h2")))
            val restored = restarted.apply("two", InflationCommand("sync"), palette) { state }
            assertTrue(restored.contestStarted)
            assertFalse(restored.preparing)
            assertEquals(0, restored.redRow().target)
            assertFailsWith<StationConflict> {
                restarted.apply("two", plan(mapOf(red to 10), restored.revision), palette) { state }
            }
            assertEquals(first.active, restored.active)
        }

    @Test
    fun `contest start closes the plan even before the first solve and rejects late edits`() =
        runBlocking {
            val batch = send(plan(mapOf(red to 30))).active.single()
            state = state.copy(contest = state.contest.copy(started = true))
            val current = send()
            assertTrue(current.contestStarted)
            assertFalse(current.preparing)
            assertEquals(batch, current.active.single())
            assertFailsWith<StationConflict> { send(plan(mapOf(red to 30), current.revision)) }
            state = solves(1)
            val live = send(InflationCommand("skip", batch.id))
            assertEquals(0L, live.redRow().deferredFor)
            assertFalse(live.active.single().preparation)
            assertEquals(1, live.active.single().planned)
        }

    @Test
    fun `a solve also ends preparation and clears deferral of the live color`() =
        runBlocking {
            val batch = send(plan(mapOf(red to 10))).active.single()
            val skipped = send(InflationCommand("skip", batch.id))
            assertTrue(skipped.redRow().deferredFor > 0L)
            state = solves(2)
            val live = send()
            assertFalse(live.preparing)
            assertEquals(0L, live.redRow().deferredFor)
            assertEquals(2, live.active.single().planned)
        }

    @Test
    fun `large opening stocks do not overflow and replay reset discards the plan`() =
        runBlocking {
            val first = send(plan(mapOf(red to 1)))
            send(InflationCommand("finish", batchId = first.active.single().id))
            val stock = send(InflationCommand("stock", color = red, quantity = Int.MAX_VALUE, expected = 0))
            val large = send(plan(mapOf(red to Int.MAX_VALUE, blue to 2), stock.revision))
            assertEquals(Int.MAX_VALUE + 1L, large.redRow().free)
            assertEquals(0, large.redRow().remaining)
            assertEquals(blue, large.active.single().color)
            database.balloonRepository.truncate(keepStationSettings = true)
            val reset = send()
            assertFalse(reset.preparing)
            assertTrue(reset.revision > large.revision)
            assertTrue(reset.colors.all { it.target == 0 })
            assertTrue(reset.active.isEmpty())
            assertEquals(Int.MAX_VALUE.toLong(), reset.redRow().free)
        }
}
