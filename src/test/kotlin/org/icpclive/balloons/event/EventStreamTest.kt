package org.icpclive.balloons.event

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.icpclive.balloons.FakeCds
import org.icpclive.balloons.TestDatabase
import org.icpclive.balloons.admin.Role
import org.icpclive.balloons.inbox
import org.icpclive.balloons.inflation.InflationCommand
import org.icpclive.balloons.inflation.InflationPalette
import org.icpclive.balloons.next
import org.icpclive.cds.api.Verdict
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class EventStreamTest {
    @TempDir
    lateinit var directory: Path

    /** One running event stream; create a second one over the same [db] to emulate a restart. */
    private class Fixture(
        val db: TestDatabase,
        val scope: CoroutineScope,
        seats: List<Seat> = emptyList(),
    ) {
        val cds = FakeCds()
        val stream = EventStream(db.module.balloonRepository, cds.flow, seats).also { scope.launch { it.consumeCds() } }

        fun inbox() = stream.inbox(scope)

        /** State a client connecting right now would get. */
        suspend fun snapshot(): State {
            val messages = Channel<ClientMessage>(Channel.UNLIMITED)
            val subscription = stream.subscribe(scope) { messages.send(it) }
            try {
                return messages.next().state!!
            } finally {
                subscription.cancel()
            }
        }

        /**
         * Waits until the balloons are exactly [expected] (run id to first-to-solve flag).
         * The order of events during a rejudge is up to the contest data library, so only the outcome is checked.
         */
        suspend fun awaitBalloons(vararg expected: Pair<String, Boolean>) {
            suspend fun balloons() = snapshot().balloons.mapValues { it.value.isFTS }
            withTimeoutOrNull(10.seconds) {
                while (balloons() != expected.toMap()) {
                    delay(20)
                }
            }
            assertEquals(expected.toMap(), balloons())
        }

        /** Starts the contest and returns an inbox that has already consumed the initial state. */
        suspend fun startedInbox() =
            inbox().also {
                cds.contest()
                it.next()
            }
    }

    private fun streamTest(
        seats: List<Seat> = emptyList(),
        block: suspend Fixture.() -> Unit,
    ) = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            Fixture(TestDatabase(directory), scope, seats).block()
        } finally {
            scope.cancel()
        }
    }

    private val ClientMessage.balloon get() = (event as BalloonUpdated).balloon

    private fun FakeCds.startWithFirstSolves(team: String = "t3") {
        contest(hiddenTeams = emptySet(), otherHall = "North")
        run("fts-a", team, "A")
        run("fts-b", team, "B")
    }

    private suspend fun Fixture.awaitRegularBalloons(vararg runs: String) {
        awaitBalloons("fts-a" to true, "fts-b" to true, *runs.map { it to false }.toTypedArray())
    }

    @Test
    fun `a volunteer can deliver one stop and finish the rest later`() =
        streamTest(listOf(Seat("t2", 0.0, 0.0, "North"), Seat("t3", 1.0, 0.0, "North"))) {
            val alice = db.addVolunteer("alice")
            val bob = db.addVolunteer("bob")
            cds.startWithFirstSolves("t1")
            cds.run("a", "t2", "A")
            cds.run("b", "t2", "B")
            cds.run("c", "t3", "A")
            awaitRegularBalloons("a", "b", "c")
            assertTrue(stream.takeBatch(3, "North", alice, "alice"))
            val id = assertNotNull(snapshot().balloons.getValue("a").batchId)
            val firstStop = DeliveryStop("t2", "North")
            assertFalse(stream.deliverBatch(id, bob, "bob", firstStop))
            assertFalse(stream.deliverBatch(id, alice, "alice", DeliveryStop("t2", "Other hall")))
            assertTrue(stream.deliverBatch(id, alice, "alice", firstStop))
            assertFalse(stream.deliverBatch(id, alice, "alice", firstStop))
            val remaining = snapshot().balloons.values.filterNot { it.delivered || it.isFTS }
            assertEquals(listOf("c"), remaining.map { it.runId })
            assertEquals(id, remaining.single().batchId)
            assertEquals("alice", remaining.single().takenBy)
            assertTrue(stream.deliverBatch(id, alice, "alice"))
            assertTrue(snapshot().balloons.values.filterNot { it.isFTS }.all { it.delivered })
        }

    @Test
    fun `manager confirmation applies only to the selected balloon and its current carrier`() =
        streamTest(listOf(Seat("B2", 1.0, 1.0, "North"))) {
            val manager = db.addVolunteer("manager", Role.MANAGER)
            val alice = db.addVolunteer("alice")
            val bob = db.addVolunteer("bob")
            cds.startWithFirstSolves()
            cds.run("a", "t1", "A")
            cds.run("b", "t1", "B")
            awaitRegularBalloons("a", "b")
            assertTrue(stream.takeBatch(2, "North", alice, "alice"))
            val before = snapshot().balloons
            assertTrue(stream.processCommand(DeliverBalloon("a", onBehalfOf = "alice"), manager))
            assertEquals(before.getValue("a").copy(delivered = true), snapshot().balloons["a"])
            assertEquals(before["b"], snapshot().balloons["b"])

            val stale = DeliverBalloon("b", onBehalfOf = "alice")
            assertTrue(stream.processCommand(DropBalloon("b"), alice))
            assertFalse(stream.processCommand(stale, manager))
            assertTrue(stream.processCommand(TakeBalloon("b"), bob))
            assertFalse(stream.processCommand(stale, manager))
            db.module.volunteerRepository.updateFlags(manager, canManage = false)
            assertFalse(stream.processCommand(DeliverBalloon("b", onBehalfOf = "bob"), manager))
            assertFalse(snapshot().balloons.getValue("b").delivered)
        }

    @Test
    fun `only the owner can return the remaining balloons of a batch`() =
        streamTest(listOf(Seat("B2", 1.0, 1.0, "North"), Seat("t2", 2.0, 1.0, "North"))) {
            val alice = db.addVolunteer("alice")
            val bob = db.addVolunteer("bob")
            cds.startWithFirstSolves()
            cds.run("a", "t1", "A")
            cds.run("b", "t1", "B")
            cds.run("manual", "t2", "A")
            awaitRegularBalloons("a", "b", "manual")
            assertTrue(stream.takeBatch(2, "North", alice, "alice"))
            val id = assertNotNull(snapshot().balloons.getValue("a").batchId)
            assertTrue(stream.processCommand(TakeBalloon("manual"), alice))
            assertEquals(id, snapshot().balloons.getValue("manual").batchId)
            assertFalse(stream.returnBatch(id, bob, "bob"))
            assertTrue(stream.processCommand(DeliverBalloon("b"), alice))
            assertTrue(stream.returnBatch(id, alice, "alice"))
            val after = snapshot().balloons
            assertNull(after.getValue("a").batchId)
            assertNull(after.getValue("a").takenBy)
            assertTrue(after.getValue("b").delivered)
            assertNull(after.getValue("manual").takenBy)
            assertNull(after.getValue("manual").batchId)
            assertTrue(stream.takeBatch(1, "North", bob, "bob"))
            assertFalse(stream.returnBatch(id, alice, "alice"))
            assertEquals("bob", snapshot().balloons.getValue("a").takenBy)
        }

    @Test
    fun `simultaneous volunteers get disjoint batches`() =
        streamTest(listOf(Seat("B2", 4.0, 2.0, "North"))) {
            val volunteers = listOf("alice", "bob").associateWith { db.addVolunteer(it) }
            cds.startWithFirstSolves()
            cds.run("r1", "t1", "A")
            cds.run("r2", "t1", "B")
            awaitRegularBalloons("r1", "r2")
            val results =
                coroutineScope {
                    volunteers.map { (login, id) -> async { stream.takeBatch(1, "North", id, login) } }.awaitAll()
                }
            assertTrue(results.all { it })
            val assigned = snapshot().balloons.values.filterNot { it.isFTS }
            assertEquals(volunteers.keys, assigned.map { it.takenBy }.toSet())
            assertEquals(2, assigned.mapNotNull { it.batchId }.distinct().size)
        }

    @Test
    fun `a manual reservation and a quantity selection share a route across restarts`() =
        streamTest(listOf(Seat("B2", 4.0, 2.0, "North"))) {
            val alice = db.addVolunteer("alice")
            val bob = db.addVolunteer("bob")
            cds.startWithFirstSolves()
            cds.run("r1", "t1", "A")
            cds.run("r2", "t1", "B")
            cds.run("manual", "t2", "A")
            awaitRegularBalloons("r1", "r2", "manual")
            assertTrue(stream.processCommand(TakeBalloon("manual"), alice))
            val batchId = assertNotNull(snapshot().balloons.getValue("manual").batchId)
            assertFalse(stream.takeBatch(5, null, alice, "alice", batchId, expectedSize = 1))
            assertTrue(stream.takeBatch(5, "North", alice, "alice", batchId, expectedSize = 1))
            assertFalse(stream.takeBatch(5, "North", alice, "alice", batchId, expectedSize = 1))
            assertEquals(batchId, snapshot().balloons.getValue("r1").batchId)
            assertEquals(batchId, snapshot().balloons.getValue("r2").batchId)
            assertFalse(stream.takeBatch(5, "North", bob, "bob"))
            assertFalse(stream.deliverBatch(batchId, bob, "bob"))
            val restarted = Fixture(db, scope, listOf(Seat("B2", 4.0, 2.0, "North")))
            restarted.cds.startWithFirstSolves()
            restarted.cds.run("r1", "t1", "A")
            restarted.cds.run("r2", "t1", "B")
            restarted.cds.run("manual", "t2", "A")
            restarted.awaitRegularBalloons("r1", "r2", "manual")
            assertEquals(batchId, restarted.snapshot().balloons.getValue("r2").batchId)
            assertTrue(restarted.stream.deliverBatch(batchId, alice, "alice"))
            val final = restarted.snapshot().balloons
            assertTrue(final.getValue("r1").delivered)
            assertTrue(final.getValue("r2").delivered)
            assertTrue(final.getValue("manual").delivered)
        }

    @Test
    fun `legacy manual reservations join each owner's route when the seating plan loads`() =
        streamTest {
            val alice = db.addVolunteer("alice")
            val bob = db.addVolunteer("bob")

            fun FakeCds.replay() {
                contest(hiddenTeams = emptySet())
                run("a", "t1", "A")
                run("b", "t2", "A")
                run("c", "t3", "A")
                run("d", "t1", "B")
                run("e", "t2", "B")
                run("f", "t3", "B")
            }
            cds.replay()
            awaitBalloons("a" to true, "b" to false, "c" to false, "d" to true, "e" to false, "f" to false)
            val existing = "existing-route"
            val oldBatch = listOf("a", "f").map { snapshot().balloons.getValue(it) }
            assertTrue(db.module.balloonRepository.changeBatch(oldBatch, alice, existing, deliver = false))
            assertTrue(stream.processCommand(TakeBalloon("b"), alice))
            assertTrue(stream.processCommand(TakeBalloon("c"), bob))
            assertTrue(stream.processCommand(TakeBalloon("d"), bob))
            assertTrue(stream.processCommand(TakeBalloon("e"), alice))
            assertTrue(stream.processCommand(DeliverBalloon("e"), alice))

            val restarted = Fixture(db, scope, listOf(Seat("B2", 0.0, 0.0, "North")))
            restarted.cds.replay()
            restarted.awaitBalloons("a" to true, "b" to false, "c" to false, "d" to true, "e" to false, "f" to false)
            val migrated = restarted.snapshot().balloons
            assertNull(migrated.getValue("a").batchId)
            assertEquals("alice", migrated.getValue("a").takenBy)
            assertEquals(existing, migrated.getValue("f").batchId)
            assertEquals(existing, migrated.getValue("b").batchId)
            val bobsRoute = assertNotNull(migrated.getValue("c").batchId)
            assertTrue(bobsRoute != existing)
            assertNull(migrated.getValue("d").batchId)
            assertEquals("bob", migrated.getValue("d").takenBy)
            assertTrue(migrated.getValue("e").delivered)
            assertNull(migrated.getValue("e").batchId)
        }

    @Test
    fun `first solves are taken separately and survive batch completion and return`() =
        streamTest(listOf(Seat("B2", 0.0, 0.0, "North"), Seat("t2", 1.0, 0.0, "North"))) {
            val alice = db.addVolunteer("alice")
            val bob = db.addVolunteer("bob")
            cds.startWithFirstSolves("t2")
            awaitRegularBalloons()
            assertFalse(stream.takeBatch(5, "North", alice, "alice"))
            assertTrue(stream.processCommand(TakeBalloon("fts-a"), alice))
            val first = snapshot().balloons.getValue("fts-a")
            assertEquals("alice", first.takenBy)
            assertNull(first.batchId)

            cds.run("ordinary", "t1", "A")
            awaitRegularBalloons("ordinary")
            assertTrue(stream.takeBatch(5, "North", alice, "alice"))
            val batchId = assertNotNull(snapshot().balloons.getValue("ordinary").batchId)
            assertTrue(stream.returnBatch(batchId, alice, "alice"))
            assertEquals(first, snapshot().balloons.getValue("fts-a"))
            assertTrue(stream.takeBatch(5, "North", alice, "alice"))
            val nextId = assertNotNull(snapshot().balloons.getValue("ordinary").batchId)
            assertTrue(stream.deliverBatch(nextId, alice, "alice"))
            assertEquals(first, snapshot().balloons.getValue("fts-a"))
            assertNull(snapshot().balloons.getValue("fts-b").takenBy)
            assertTrue(stream.processCommand(DropBalloon("fts-a"), alice))
            assertTrue(stream.processCommand(TakeBalloon("fts-a"), bob))
            assertTrue(stream.processCommand(DeliverBalloon("fts-a"), bob))
        }

    @Test
    fun `a delivered physical balloon stays spent after a rejudge and before runs reload`() =
        streamTest(listOf(Seat("B2", 0.0, 0.0, "spb"))) {
            val runner = db.addVolunteer("runner")
            val inventory = db.module.inflationRepository
            val palette = InflationPalette.load()
            val red = assertNotNull(palette.key("#ff0000"))
            cds.contest(firstTeamHall = "spb")
            cds.run("first", "t2", "A")
            cds.run("issued", "t1", "A")
            awaitBalloons("first" to true, "issued" to false)
            inventory.apply("desk", InflationCommand("stock", color = red, quantity = 1, expected = 0), palette, stream::snapshot)
            assertTrue(stream.takeBatch(1, "spb", runner, "runner"))
            val id = assertNotNull(snapshot().balloons.getValue("issued").batchId)
            assertTrue(stream.deliverBatch(id, runner, "runner"))
            cds.run("issued", "t1", "A", Verdict.WrongAnswer)
            awaitBalloons("first" to true)
            assertEquals(0L, inventory.deliveryStock(stream.snapshot(), palette).free[red])
            val beforeReload = State(Contest("", emptyList(), emptyList()), emptyMap())
            assertEquals(0L, inventory.deliveryStock(beforeReload, palette).free[red])
        }

    @Test
    fun `a rejudge updates batch membership without changing the owner`() =
        streamTest(listOf(Seat("t2", 1.0, 0.0, "North"))) {
            val alice = db.addVolunteer("alice")
            cds.contest(otherHall = "North")
            cds.run("first", "t1", "A")
            cds.run("next", "t2", "A")
            awaitBalloons("first" to true, "next" to false)
            assertTrue(stream.takeBatch(1, "North", alice, "alice"))
            val batchId = assertNotNull(snapshot().balloons.getValue("next").batchId)
            cds.run("first", "t1", "A", verdict = Verdict.WrongAnswer)
            awaitBalloons("next" to true)
            assertEquals("alice", snapshot().balloons.getValue("next").takenBy)
            assertNull(snapshot().balloons.getValue("next").batchId)
            assertFalse(stream.deliverBatch(batchId, alice, "alice"))
            assertFalse(stream.returnBatch(batchId, alice, "alice"))

            cds.run("first", "t1", "A")
            awaitBalloons("first" to true, "next" to false)
            assertEquals("alice", snapshot().balloons.getValue("next").takenBy)
            assertNotNull(snapshot().balloons.getValue("next").batchId)
        }

    @Test
    fun `duplicate picker follows CDS color corrections while reports keep their physical color`() =
        streamTest {
            val messages = startedInbox()
            stream.updateColors(mapOf("B" to "#123456"))
            val updated = (messages.next().event as ContestUpdated).contest
            assertEquals(listOf("B"), updated.balloonColors.single { it.hex == "#123456" }.problems)
            assertEquals(EventStream.ReportResult.CREATED, stream.reportDuplicate("t1", "#123456", "alice"))
            stream.updateColors(mapOf("B" to "#fe0000"))
            val current = snapshot()
            assertEquals(listOf("A", "B"), current.contest.balloonColors.single { it.hex == "#94161b" }.problems)
            assertEquals("#123456", current.duplicates.single().color)
            assertEquals(EventStream.ReportResult.INVALID, stream.reportDuplicate("t2", "#123456", "alice"))
        }

    @Test
    fun `concurrent reports share one entry per team and physical color until reset`() =
        streamTest {
            startedInbox()
            val results =
                coroutineScope {
                    listOf("#ff0000", "#94161b").map { color ->
                        async { stream.reportDuplicate("t1", color, "runner") }
                    }.awaitAll()
                }
            assertEquals(setOf(EventStream.ReportResult.CREATED, EventStream.ReportResult.ALREADY_OPEN), results.toSet())
            assertEquals(EventStream.ReportResult.CREATED, stream.reportDuplicate("t1", "#0000ff", "runner"))
            assertEquals(EventStream.ReportResult.CREATED, stream.reportDuplicate("t2", "#ff0000", "runner"))
            val reports = snapshot().duplicates
            assertEquals(3, reports.size)
            val restarted = Fixture(db, scope)
            restarted.startedInbox()
            assertEquals(reports, restarted.snapshot().duplicates)
            db.module.balloonRepository.truncate()
            assertTrue(db.module.balloonRepository.duplicateReports().isEmpty())
        }

    @Test
    fun `subscriber first receives the state with the contest`() =
        streamTest {
            val inbox = inbox()
            cds.contest("Finals")

            val message = inbox.next()
            assertNull(message.event)
            val contest = assertNotNull(message.state).contest
            assertEquals("Finals", contest.name)
            assertEquals(emptyMap(), message.state.balloons)

            // Hidden team is dropped; teams are named by their place and sorted by it, falling back to the id.
            assertEquals(
                listOf(Team("t1", "B2", "Team t1", "North"), Team("t2", "t2", "Team t2", null)),
                contest.teams,
            )
            assertEquals(listOf("A", "B"), contest.problems.map { it.alias })
            assertEquals(listOf("Problem A", "Problem B"), contest.problems.map { it.name })
            assertNotNull(contest.problems[0].color)
            assertNull(contest.problems[1].color)
        }

    @Test
    fun `contest change is sent as an event`() =
        streamTest {
            val inbox = startedInbox()
            cds.contest("Renamed")

            assertEquals("Renamed", (inbox.next().event as ContestUpdated).contest.name)
        }

    @Test
    fun `accepted run becomes a balloon`() =
        streamTest {
            val inbox = startedInbox()
            cds.run("r1", team = "t1", problem = "A")

            assertEquals(
                BalloonUpdated(Balloon("r1", isFTS = true, teamId = "t1", problemId = "A", time = 1.minutes)),
                inbox.next().event,
            )
        }

    @Test
    fun `only the first solution of a problem is marked first to solve`() =
        streamTest {
            val inbox = startedInbox()
            cds.run("r1", team = "t1", problem = "A")
            cds.run("r2", team = "t2", problem = "A")
            cds.run("r3", team = "t2", problem = "B")

            assertEquals(
                listOf("r1" to true, "r2" to false, "r3" to true),
                List(3) { inbox.next().balloon }.map { it.runId to it.isFTS },
            )
        }

    @Test
    fun `rejected, hidden and repeated accepted runs give no balloons`() =
        streamTest {
            val inbox = startedInbox()
            cds.run("rejected", team = "t1", problem = "A", verdict = Verdict.WrongAnswer)
            cds.run("hidden", team = "t1", problem = "B", isHidden = true)
            cds.run("hidden-team", team = "t3", problem = "B")
            cds.run("first", team = "t2", problem = "A")
            cds.run("again", team = "t2", problem = "A")
            cds.run("last", team = "t2", problem = "B")

            // Runs are processed in order, so anything published for the skipped ones would show up before "last".
            assertEquals("first", inbox.next().balloon.runId)
            assertEquals("last", inbox.next().balloon.runId)
        }

    @Test
    fun `balloon is recalled when its run is rejudged to rejected`() =
        streamTest {
            val inbox = startedInbox()
            cds.run("r1", team = "t1", problem = "A")
            assertEquals("r1", inbox.next().balloon.runId)

            cds.run("r1", team = "t1", problem = "A", verdict = Verdict.WrongAnswer)
            assertEquals(BalloonDeleted("r1"), inbox.next().event)

            cds.run("r2", team = "t2", problem = "B")
            inbox.next()
            assertEquals(setOf("r2"), inbox().next().state?.balloons?.keys)
        }

    @Test
    fun `balloon moves to an older run rejudged to accepted and keeps its delivery`() =
        streamTest {
            val alice = db.addVolunteer("alice")
            val inbox = startedInbox()
            cds.run("older", team = "t1", problem = "A", verdict = Verdict.WrongAnswer)
            cds.run("newer", team = "t1", problem = "A")
            assertEquals("newer", inbox.next().balloon.runId)
            assertTrue(stream.processCommand(TakeBalloon("newer"), alice))

            cds.run("older", team = "t1", problem = "A")

            awaitBalloons("older" to true)
            snapshot().balloons.getValue("older").let {
                assertEquals(1.minutes, it.time)
                assertEquals("alice", it.takenBy)
            }
            assertTrue(stream.processCommand(DeliverBalloon("older"), alice))
            assertFalse(stream.processCommand(DeliverBalloon("newer"), alice))
        }

    @Test
    fun `first to solve passes to the next team when the first solution is rejudged to rejected`() =
        streamTest {
            startedInbox()
            cds.run("r1", team = "t1", problem = "A")
            cds.run("r2", team = "t2", problem = "A")
            awaitBalloons("r1" to true, "r2" to false)

            cds.run("r1", team = "t1", problem = "A", verdict = Verdict.WrongAnswer)

            awaitBalloons("r2" to true)
        }

    @Test
    fun `first to solve passes to the next team when the first team becomes hidden`() =
        streamTest {
            startedInbox()
            cds.run("r1", team = "t1", problem = "A")
            cds.run("r2", team = "t2", problem = "A")
            awaitBalloons("r1" to true, "r2" to false)

            cds.contest(hiddenTeams = setOf("t1", "t3"))

            awaitBalloons("r2" to true)
            assertEquals(listOf("t2"), snapshot().contest.teams.map { it.id })
        }

    @Test
    fun `first to solve passes to an older run rejudged to accepted`() =
        streamTest {
            startedInbox()
            cds.run("older", team = "t1", problem = "A", verdict = Verdict.WrongAnswer)
            cds.run("newer", team = "t2", problem = "A")
            awaitBalloons("newer" to true)

            cds.run("older", team = "t1", problem = "A")

            awaitBalloons("older" to true, "newer" to false)
        }

    @Test
    fun `late subscriber receives current state and then only new events`() =
        streamTest {
            val first = startedInbox()
            cds.run("r1", team = "t1", problem = "A")
            first.next()

            val late = inbox()
            val state = assertNotNull(late.next().state)
            assertEquals("Test contest", state.contest.name)
            assertEquals(setOf("r1"), state.balloons.keys)

            cds.run("r2", team = "t2", problem = "B")
            assertEquals("r2", late.next().balloon.runId)
            assertEquals("r2", first.next().balloon.runId)
        }

    @Test
    fun `balloon is taken, dropped, taken by another volunteer and delivered`() =
        streamTest {
            val alice = db.addVolunteer("alice")
            val bob = db.addVolunteer("bob")
            val inbox = startedInbox()
            cds.run("r1", team = "t1", problem = "A")
            inbox.next()

            assertTrue(stream.processCommand(TakeBalloon("r1"), alice))
            inbox.next().balloon.let {
                assertEquals("alice", it.takenBy)
                assertFalse(it.delivered)
            }

            assertTrue(stream.processCommand(DropBalloon("r1"), alice))
            assertNull(inbox.next().balloon.takenBy)

            assertTrue(stream.processCommand(TakeBalloon("r1"), bob))
            assertEquals("bob", inbox.next().balloon.takenBy)

            assertTrue(stream.processCommand(DeliverBalloon("r1"), bob))
            inbox.next().balloon.let {
                assertEquals("bob", it.takenBy)
                assertTrue(it.delivered)
            }
        }

    @Test
    fun `volunteers can not interfere with a balloon taken by someone else`() =
        streamTest {
            val alice = db.addVolunteer("alice")
            val bob = db.addVolunteer("bob")
            val inbox = startedInbox()
            cds.run("r1", team = "t1", problem = "A")
            inbox.next()
            assertTrue(stream.processCommand(TakeBalloon("r1"), alice))
            inbox.next()

            assertFalse(stream.processCommand(TakeBalloon("r1"), bob))
            assertFalse(stream.processCommand(DropBalloon("r1"), bob))
            assertFalse(stream.processCommand(DeliverBalloon("r1"), bob))

            // Nothing was published for the failed commands: the next event is alice's delivery.
            assertTrue(stream.processCommand(DeliverBalloon("r1"), alice))
            inbox.next().balloon.let {
                assertEquals("alice", it.takenBy)
                assertTrue(it.delivered)
            }
        }

    @Test
    fun `balloon can not be delivered before it is taken or dropped after delivery`() =
        streamTest {
            val alice = db.addVolunteer("alice")
            val inbox = startedInbox()
            cds.run("r1", team = "t1", problem = "A")
            inbox.next()

            assertFalse(stream.processCommand(DeliverBalloon("r1"), alice))
            assertFalse(stream.processCommand(DropBalloon("r1"), alice))

            assertTrue(stream.processCommand(TakeBalloon("r1"), alice))
            assertTrue(stream.processCommand(DeliverBalloon("r1"), alice))
            assertFalse(stream.processCommand(DropBalloon("r1"), alice))

            assertEquals("alice", inbox.next().balloon.takenBy)
            assertTrue(inbox.next().balloon.delivered)
        }

    @Test
    fun `repeating a command succeeds without a new event`() =
        streamTest {
            val alice = db.addVolunteer("alice")
            val inbox = startedInbox()
            cds.run("r1", team = "t1", problem = "A")
            inbox.next()

            assertTrue(stream.processCommand(TakeBalloon("r1"), alice))
            assertTrue(stream.processCommand(TakeBalloon("r1"), alice))
            assertTrue(stream.processCommand(DeliverBalloon("r1"), alice))
            assertTrue(stream.processCommand(DeliverBalloon("r1"), alice))

            assertFalse(inbox.next().balloon.delivered)
            assertTrue(inbox.next().balloon.delivered)
            cds.run("r2", team = "t2", problem = "B")
            assertEquals("r2", inbox.next().balloon.runId)
        }

    @Test
    fun `command for an unknown run fails`() =
        streamTest {
            val alice = db.addVolunteer("alice")
            startedInbox()

            assertFalse(stream.processCommand(TakeBalloon("nope"), alice))
        }

    @Test
    fun `recalled balloon can not be taken`() =
        streamTest {
            val alice = db.addVolunteer("alice")
            val inbox = startedInbox()
            cds.run("r1", team = "t1", problem = "A")
            inbox.next()
            cds.run("r1", team = "t1", problem = "A", verdict = Verdict.WrongAnswer)
            inbox.next()

            assertFalse(stream.processCommand(TakeBalloon("r1"), alice))
        }

    @Test
    fun `deliveries survive a restart`() =
        streamTest {
            val alice = db.addVolunteer("alice")
            val inbox = startedInbox()
            cds.run("r1", team = "t1", problem = "A")
            cds.run("r2", team = "t2", problem = "B")
            inbox.next()
            inbox.next()
            assertTrue(stream.processCommand(TakeBalloon("r1"), alice))
            assertTrue(stream.processCommand(DeliverBalloon("r1"), alice))
            assertTrue(stream.processCommand(TakeBalloon("r2"), alice))

            // New stream over the same database, the contest system replays its runs from the beginning.
            val restarted = Fixture(db, scope)
            val newInbox = restarted.startedInbox()
            restarted.cds.run("r1", team = "t1", problem = "A")
            restarted.cds.run("r2", team = "t2", problem = "B")

            newInbox.next().balloon.let {
                assertEquals("r1", it.runId)
                assertEquals("alice", it.takenBy)
                assertTrue(it.delivered)
            }
            newInbox.next().balloon.let {
                assertEquals("r2", it.runId)
                assertEquals("alice", it.takenBy)
                assertFalse(it.delivered)
            }
        }
}
