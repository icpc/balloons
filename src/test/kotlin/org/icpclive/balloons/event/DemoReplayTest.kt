package org.icpclive.balloons.event

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.icpclive.balloons.TestDatabase
import org.icpclive.balloons.inflation.InflationCommand
import org.icpclive.balloons.inflation.InflationPalette
import org.icpclive.balloons.inflation.StationConflict
import org.icpclive.balloons.next
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class DemoReplayTest {
    @TempDir lateinit var directory: Path

    private val contest =
        Contest(
            "Demo",
            listOf(Team("t1", "101", "Team 1", "A"), Team("t2", "102", "Team 2", "spb")),
            listOf(Problem("P", "P", "Pink", "#ffc0cb")),
            listOf(Seat("101", 1.0, 0.0, "A"), Seat("102", 2.0, 0.0, "spb")),
        )
    private val sample =
        listOf(
            Balloon("first", true, "t1", "P", 1.minutes),
            Balloon("regular", false, "t2", "P", 5.minutes, "old runner", delivered = true),
        ).associateBy { it.runId }

    @Test
    fun `contest timestamps scale to ten minutes and each solve reaches its table once`() =
        runBlocking {
            var now = 15_000L
            val replay = DemoReplay(State(contest, sample), nowMs = { now })
            replay.restart()
            val released = mutableListOf<Balloon>()

            suspend fun tick(ms: Long) {
                now = 15_000 + ms
                replay.releaseDue { released.add(it) }
            }
            tick(119_999)
            assertTrue(released.isEmpty())
            tick(120_000)
            assertEquals(listOf("t1"), released.map { it.teamId })
            tick(599_999)
            assertEquals(1, replay.status().released)
            tick(600_000)
            tick(900_000)
            assertEquals(listOf("t1", "t2"), released.map { it.teamId })
            assertEquals(600_000, replay.status().elapsedMs)
            assertFalse(released.last().delivered)
            assertNull(released.last().takenBy)
        }

    @Test
    fun `restart resets both queues and connected clients while keeping the station and volunteer`() =
        runBlocking {
            val db = TestDatabase(directory)
            val user = db.addVolunteer("runner")
            val palette = InflationPalette.load()
            var now = 0L
            val stream =
                EventStream(
                    db.module.balloonRepository,
                    emptyFlow(),
                    demoReplay = DemoReplay(State(contest, sample), nowMs = { now }),
                    inflation = db.module.inflationRepository,
                    palette = palette,
                )

            suspend fun station(command: InflationCommand) =
                db.module.inflationRepository.apply("station-1", command, palette, stream::snapshot)

            val initial = assertNotNull(stream.restartReplay())
            val client = Channel<ClientMessage>(Channel.UNLIMITED)
            val subscription = stream.subscribe(this) { client.send(it) }
            try {
                assertTrue(client.next().state!!.balloons.isEmpty())
                now = 600_000
                stream.advanceReplay()
                assertTrue(client.next().event is BalloonUpdated)
                assertTrue(client.next().event is BalloonUpdated)
                val id = stream.snapshot().balloons.values.single { !it.isFTS }.runId
                val batch = station(InflationCommand("resume")).active.single()
                val done = station(InflationCommand("finish", batch.id))
                assertEquals(1, done.undo?.confirmed)
                assertTrue(stream.takeBatch(1, "spb", user, "runner"))
                val deliveryId = assertNotNull(stream.snapshot().balloons[id]?.batchId)
                assertTrue(stream.deliverBatch(deliveryId, user, "runner"))
                station(InflationCommand("settings", batchSize = 20, skipLength = 7))
                assertEquals(EventStream.ReportResult.CREATED, stream.reportDuplicate("t2", "#ffc0cb", "runner"))

                val fresh = assertNotNull(stream.restartReplay(initial.generation))
                assertNotEquals(initial.generation, fresh.generation)
                assertEquals(0, fresh.released)
                assertNull(stream.restartReplay(initial.generation))
                while (client.next().state == null) { /* Drain the delivery updates before the reset snapshot. */ }
                assertTrue(stream.snapshot().balloons.isEmpty())
                assertTrue(stream.snapshot().duplicates.isEmpty())
                assertTrue(db.module.balloonRepository.duplicateReports().isEmpty())
                val empty = station(InflationCommand("sync"))
                assertEquals(done.number, empty.number)
                assertFalse(empty.paused)
                assertEquals(20, empty.batchSize)
                assertEquals(7, empty.skipLength)
                assertNull(empty.undo)
                assertTrue(empty.active.isEmpty())
                assertFailsWith<StationConflict> { station(InflationCommand("finish", batch.id)) }

                now += 600_000
                stream.advanceReplay()
                assertFalse(stream.processCommand(TakeBalloon(id), user))
                assertFalse(stream.takeBatch(1, "spb", user, "runner"))
                val next = station(InflationCommand("sync")).active.single()
                assertEquals(1, next.planned)
                station(InflationCommand("finish", next.id))
                assertTrue(stream.takeBatch(1, "spb", user, "runner"))
            } finally {
                subscription.cancel()
            }
        }
}
