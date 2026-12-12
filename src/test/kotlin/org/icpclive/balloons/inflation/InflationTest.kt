package org.icpclive.balloons.inflation

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.icpclive.balloons.TestDatabase
import org.icpclive.balloons.admin.Role
import org.icpclive.balloons.apiTest
import org.icpclive.balloons.db.DatabaseConfig
import org.icpclive.balloons.event.Balloon
import org.icpclive.balloons.event.Contest
import org.icpclive.balloons.event.Problem
import org.icpclive.balloons.event.State
import org.icpclive.balloons.event.Team
import org.icpclive.balloons.json
import org.icpclive.balloons.text
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.SQLIntegrityConstraintViolationException
import java.util.UUID
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class InflationTest {
    @TempDir
    lateinit var directory: Path
    private val palette = InflationPalette.load()
    private val yellow = palette.key("#ffff00")!!
    private val blue = palette.key("#0000ff")!!
    private val first = UUID.randomUUID().toString()
    private val second = UUID.randomUUID().toString()
    private val testDatabase by lazy { TestDatabase(directory) }
    private val database get() = testDatabase.module
    private val repo get() = database.inflationRepository
    private var state = contest(23, 18)

    private fun contest(
        yellows: Int,
        blues: Int,
        unknown: Int = 0,
    ): State {
        val problems = listOf(Problem("A", "A", "A", "#FFFF00FF"), Problem("B", "B", "B", "#0000ff"), Problem("C", "C", "C", null))
        val balloons = mutableListOf<Balloon>()
        for ((problem, count) in listOf("A" to yellows, "B" to blues, "C" to unknown)) {
            repeat(count + 1) { index ->
                val id = "$problem$index"
                balloons.add(Balloon(id, index == 0, "team$index", problem, balloons.size.seconds, takenBy = "runner", delivered = true))
            }
        }
        val teams = (0..maxOf(yellows, blues, unknown)).map { Team("team$it", it.toString(), "Team $it", "spb") }
        return State(Contest("test", teams, problems), balloons.associateBy { it.runId })
    }

    private suspend fun send(
        type: String,
        station: String = first,
        batch: String? = null,
    ) = repo.apply(station, InflationCommand(type, batchId = batch), palette) { state }

    private fun InflationView.mine() = active.single { it.station == number }

    private fun InflationView.row(key: String) = colors.single { it.color == key }

    @Test
    fun `delivery counts each issued ordinary spb balloon once and follows corrections to production`() =
        runBlocking {
            state = contest(8, 0, 1)
            val teams = state.contest.teams.map { if (it.id == "team4") it.copy(hall = "other") else it }
            val problems = state.contest.problems + Problem("D", "D", "D", yellow)
            state =
                state.copy(
                    contest = state.contest.copy(teams = teams, problems = problems),
                    balloons =
                        state.balloons.mapValues { (id, b) ->
                            when (id) {
                                "A1" -> b.copy(delivered = false)
                                "A2" -> b.copy(takenBy = null)
                                "A3" -> b.copy(problemId = "D", delivered = false)
                                "A5", "A6", "A7", "A8" -> b.copy(takenBy = null, delivered = false)
                                else -> b
                            }
                        },
                )

            val runner = testDatabase.addVolunteer("runner")
            DatabaseConfig(directory.resolve("h2")).createConnection().use { connection ->
                val sql = "insert into balloon(team_id, problem_id, volunteer_id, delivered) values(?,?,?,?)"
                connection.prepareStatement(sql).use { insert ->
                    for (balloon in state.balloons.values) {
                        insert.setString(1, balloon.teamId)
                        insert.setString(2, balloon.problemId)
                        insert.setObject(3, runner.takeIf { balloon.takenBy != null })
                        insert.setBoolean(4, balloon.delivered)
                        insert.addBatch()
                    }
                    insert.executeBatch()
                }
            }

            suspend fun snapshot() = repo.deliveryStock(state, palette)
            val initial = snapshot()
            assertTrue(initial.queueRank.isEmpty())
            assertEquals(-3L, initial.free[yellow])
            assertEquals(mapOf("A" to yellow, "B" to blue, "C" to null, "D" to yellow), initial.problemColors)
            val station = repo.apply(first, InflationCommand("stock", color = "#FFFF00", expected = 0, quantity = 4), palette) { state }
            assertEquals(1L, station.number)
            val batch = send("resume").mine()
            assertEquals(3, batch.planned)
            assertEquals(1L, snapshot().free[yellow])
            repo.apply(first, InflationCommand("finish", batchId = batch.id, quantity = 1), palette) { state }
            assertEquals(2L, snapshot().free[yellow])
            send("undo", batch = batch.id)
            assertEquals(1L, snapshot().free[yellow])

            assertTrue(database.balloonRepository.deliverBalloon(state.balloons.getValue("A1"), runner))
            assertEquals(1L, snapshot().free[yellow])
            assertTrue(database.balloonRepository.dropBalloon(state.balloons.getValue("A3"), runner))
            assertEquals(2L, snapshot().free[yellow])
        }

    @Test
    fun `delivery keeps recorded colors through a feed restart and resolves older pickups by team and problem`() =
        runBlocking {
            val repository = repo
            val problems = state.contest.problems.map { if (it.id == "A") it.copy(color = blue) else it }
            state = state.copy(contest = state.contest.copy(problems = problems), balloons = emptyMap())
            DatabaseConfig(directory.resolve("h2")).createConnection().use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeUpdate(
                        """insert into balloon(team_id,problem_id,delivered,track_stock,stock_color,batch_id) values
                            ('team1','A',true,true,'$yellow',null),
                            ('team2','A',true,false,null,'batch'),
                            ('team3','A',true,null,null,'batch'),
                            ('team4','A',true,true,null,null),
                            ('team5','A',false,true,'$yellow',null)""",
                    )
                }
            }
            val afterRecall = repository.deliveryStock(state, palette)
            assertEquals(-1L, afterRecall.free[yellow])
            assertEquals(-2L, afterRecall.free[blue])
            val restarted = InflationRepository(DatabaseConfig(directory.resolve("h2")))
            val beforeFeed = State(Contest("", emptyList(), emptyList()), emptyMap())
            assertEquals(mapOf(yellow to -1L), restarted.deliveryStock(beforeFeed, palette).free)
        }

    @Test
    fun `station refills stock spent on a solve that was recalled`() =
        runBlocking {
            state = contest(2, 0)
            val runner = testDatabase.addVolunteer("runner")
            val issued = state.balloons.getValue("A1")
            val waiting = state.balloons.getValue("A2").copy(takenBy = null, delivered = false)
            state = state.copy(balloons = mapOf(issued.runId to issued, waiting.runId to waiting))
            assertTrue(database.balloonRepository.reserveBalloon(issued, runner, StockAtPickup(true, yellow)))
            assertTrue(database.balloonRepository.deliverBalloon(issued, runner))
            repo.apply(first, InflationCommand("stock", color = yellow, expected = 0, quantity = 1), palette) { state }
            assertEquals(1, send("sync").row(yellow).remaining)

            state = state.copy(balloons = mapOf(waiting.runId to waiting))
            assertEquals(0L, repo.deliveryStock(state, palette).free[yellow])
            assertEquals(1, send("sync").row(yellow).remaining)
            val batch = send("resume").mine()
            assertEquals(yellow, batch.color)
            assertEquals(1, batch.planned)
            assertTrue(send("finish", batch = batch.id).active.isEmpty())
            assertEquals(1L, repo.deliveryStock(state, palette).free[yellow])
        }

    @Test
    fun `an overdrawn color covers live demand before preparation and replaces a loss once`() =
        runBlocking {
            state = contest(2, 0, 1)
            val runner = testDatabase.addVolunteer("runner")
            val issued = state.balloons.getValue("A1")
            val unknown = state.balloons.getValue("C1")
            val waiting = state.balloons.getValue("A2").copy(takenBy = null, delivered = false)
            assertTrue(database.balloonRepository.reserveBalloon(issued, runner, StockAtPickup(true, yellow)))
            assertTrue(database.balloonRepository.reserveBalloon(unknown, runner, StockAtPickup(false)))
            state = state.copy(balloons = mapOf(unknown.runId to unknown))
            val idle = send("sync")
            assertEquals(0, idle.unassigned)
            assertEquals(-1L, idle.row(yellow).free)
            assertEquals(0, idle.row(yellow).liveNeeded)

            state = state.copy(balloons = state.balloons + (waiting.runId to waiting))
            val plan = InflationCommand("prepare", targets = mapOf(yellow to 1), revision = idle.revision)
            val live = repo.apply(first, plan, palette) { state }
            assertFalse(live.mine().preparation)
            assertEquals(2, live.mine().planned)
            assertEquals(2, live.row(yellow).liveNeeded)
            assertEquals(0, live.row(yellow).liveRemaining)
            val ready = send("finish", batch = live.mine().id)
            assertTrue(ready.active.isEmpty())
            assertEquals(1L, ready.row(yellow).free)
            assertEquals(1L, ready.row(yellow).planReady)

            val loss = InflationCommand("loss", quantity = 1, color = yellow, expected = 0, operationId = UUID.randomUUID().toString())
            val replacement = repo.apply(first, loss, palette) { state }
            assertEquals(1, replacement.mine().planned)
            assertFalse(replacement.mine().preparation)
            assertTrue(send("finish", batch = replacement.mine().id).active.isEmpty())
        }

    @Test
    fun `delivery reads active colors and earliest eligible queue position across stations without reserving work`() =
        runBlocking {
            state = contest(0, 0)
            send("resume")
            send("resume", second)
            state = contest(12, 10, 8)
            val red = palette.key("#ff0000")!!
            val problems = state.contest.problems.map { if (it.id == "C") it.copy(color = red) else it }
            state = state.copy(contest = state.contest.copy(problems = problems))

            suspend fun ranks() = repo.deliveryStock(state, palette).queueRank
            assertEquals(mapOf(yellow to 1, blue to 2, red to 3), ranks())
            assertEquals(mapOf(yellow to 1, blue to 2, red to 3), ranks())
            val active = send("sync").mine()
            assertEquals(yellow, active.color)
            assertEquals(mapOf(yellow to 0, blue to 1, red to 2), ranks())
            send("skip", batch = active.id)
            assertEquals(mapOf(blue to 0, yellow to 1, red to 1), ranks())
            send("pause", second)
            assertEquals(mapOf(blue to 0, red to 1), ranks())
            send("pause")
            assertEquals(mapOf(blue to 0), ranks())
        }

    @Test
    fun `delivery sees the previous station color win a queue tie`() =
        runBlocking {
            state = contest(0, 1)
            val active = send("resume").mine()
            send("finish", batch = active.id)
            state = contest(2, 3)
            assertEquals(mapOf(blue to 1, yellow to 2), repo.deliveryStock(state, palette).queueRank)
        }

    @Test
    fun `only ordinary solves by spb teams enter inflation including the awaiting-color count`() =
        runBlocking {
            state = contest(20, 5, 5)
            val teams =
                state.contest.teams.filterNot { it.id == "team5" }.map { team ->
                    val hall =
                        when (team.id) {
                            "team0", "team1", "team2" -> "spb"
                            "team3" -> null
                            "team4" -> ""
                            else -> "other"
                        }
                    team.copy(hall = hall)
                }
            state = state.copy(contest = state.contest.copy(teams = teams))
            val waiting = send("sync")
            assertEquals(2, waiting.row(yellow).remaining)
            assertEquals(2, waiting.row(blue).remaining)
            assertEquals(2, waiting.unassigned)
            assertEquals(2, send("resume").mine().planned)

            // A feed update can move a team to a different hall while a batch is already in hand.
            state = state.copy(contest = state.contest.copy(teams = teams.filterNot { it.hall == "spb" }))
            val other = send("resume", second)
            assertEquals(0, other.unassigned)
            assertTrue(other.colors.all { it.remaining == 0 })
            assertTrue(other.active.none { it.station == other.number })
            assertEquals(2, send("sync").mine().planned)

            state = state.copy(contest = state.contest.copy(teams = teams.map { if (it.id == "team3") it.copy(hall = "spb") else it }))
            assertEquals(3, send("sync").unassigned)
        }

    @Test
    fun `simultaneous reservations survive restart and retry without touching delivery`() =
        runBlocking {
            val views = listOf(first, second).map { async { send("resume", it) } }.awaitAll()
            val assigned = views.map { it.mine() }
            assertEquals(setOf(yellow, blue), assigned.map { it.color }.toSet())
            assertEquals(listOf(15, 15), assigned.map { it.planned })
            val restarted = InflationRepository(DatabaseConfig(directory.resolve("h2")))
            val current = restarted.apply(first, InflationCommand("sync"), palette) { state }
            assertEquals(assigned[0], current.mine())
            assertEquals(8, current.row(yellow).remaining)
            assertEquals(3, current.row(blue).remaining)
            assertFailsWith<StationConflict> { send("finish", second, assigned[0].id) }
            val done = send("finish", first, assigned[0].id)
            assertEquals(15, done.undo!!.confirmed)
            assertFailsWith<StationConflict> { send("finish", first, assigned[0].id) }
            val restored = send("undo", first, assigned[0].id)
            assertEquals(assigned[0].color, restored.mine().color)
            assertEquals(15, restored.mine().planned)
            assertEquals(assigned[1], restored.active.single { it.station == views[1].number })
        }

    @Test
    fun `partial completion, deferred pause, short final batch and reset`() =
        runBlocking {
            state = contest(15, 0)
            val batch = send("resume").mine()
            send("pause")
            repo.apply(first, InflationCommand("settings", batchSize = 10, skipLength = 3), palette) { state }
            assertEquals(batch, send("sync").mine())
            assertFailsWith<IllegalArgumentException> { repo.apply(first, InflationCommand("finish", batch.id, 16), palette) { state } }
            val partial = repo.apply(first, InflationCommand("finish", batch.id, 9), palette) { state }
            assertEquals(9, partial.undo!!.confirmed)
            assertEquals(0, partial.active.size)
            assertEquals(6, partial.row(yellow).remaining)
            assertEquals(6, send("resume").mine().planned)
            database.balloonRepository.truncate()
            val reset = send("sync")
            assertEquals(0, reset.active.size)
            assertNull(reset.undo)
            assertEquals(15, reset.row(yellow).remaining)
        }

    @Test
    fun `loss is charged exactly once across stations and reopens only the missing quantity`() =
        runBlocking {
            state = contest(5, 0)
            val batch = send("resume").mine()
            send("pause")
            send("finish", batch = batch.id)
            val loss = InflationCommand("loss", quantity = 1, operationId = UUID.randomUUID().toString(), color = "#FEFF01", expected = 0)
            val calls =
                listOf(first, second).map { station ->
                    async { runCatching { repo.apply(station, loss, palette) { state } }.exceptionOrNull() }
                }.awaitAll()
            assertEquals(1, calls.count { it == null })
            assertEquals(1, calls.count { it is StationConflict })
            val after = send("sync", second).row(yellow)
            assertEquals(4L, after.free)
            assertEquals(1L, after.lost)
            assertEquals(1, after.remaining)
            assertEquals(4L, repo.deliveryStock(state, palette).free[yellow])
            assertFailsWith<StationConflict> { send("undo", batch = batch.id) }
            assertFailsWith<StationConflict> { repo.apply(first, loss.copy(expected = 1), palette) { state } }
            val next = loss.copy(operationId = UUID.randomUUID().toString())
            assertFailsWith<StationConflict> { repo.apply(first, next, palette) { state } }
            assertFailsWith<StationConflict> { repo.apply(first, next.copy(quantity = 5, expected = 1), palette) { state } }
            assertFailsWith<IllegalArgumentException> { repo.apply(first, next.copy(quantity = 0, expected = 1), palette) { state } }
            assertEquals(1, send("resume", second).mine().planned)
            assertTrue(send("resume").active.none { it.station == batch.station })
            database.balloonRepository.truncate(keepStationSettings = true)
            assertEquals(0L, send("sync").row(yellow).lost)
        }

    @Test
    fun `ready loss uses up spare opening stock before requesting a replacement`() =
        runBlocking {
            state = contest(3, 0)
            val stock = InflationCommand("stock", color = yellow, quantity = 4, expected = 0)
            repo.apply(first, stock, palette) { state }
            val loss = InflationCommand("loss", color = yellow, quantity = 1, expected = 0, operationId = UUID.randomUUID().toString())
            val row = repo.apply(first, loss, palette) { state }.row(yellow)
            assertEquals(4, row.stock)
            assertEquals(3L, row.free)
            assertEquals(0, row.remaining)
            val restarted = InflationRepository(DatabaseConfig(directory.resolve("h2")))
            assertEquals(3L, restarted.deliveryStock(state, palette).free[yellow])
            assertFailsWith<StationConflict> { repo.apply(second, stock.copy(quantity = 0, expected = 4), palette) { state } }
            assertEquals(3L, send("sync").row(yellow).free)
        }

    @Test
    fun `stock, missing colors, late assignment, FTS and fixed assignment`() =
        runBlocking {
            state = contest(200, 0, 6)
            val opening = InflationCommand("stock", color = yellow, quantity = 200, expected = 0)
            repo.apply(first, opening, palette) { state }
            val held = send("resume")
            assertEquals(6, held.unassigned)
            assertEquals(0, held.active.size)
            state = contest(201, 0, 6)
            val one = send("sync").mine()
            assertEquals(1, one.planned)
            val problems = state.contest.problems.map { if (it.id == "C") it.copy(color = "#0000ffff") else it }
            state = state.copy(contest = state.contest.copy(problems = problems))
            val changed = send("sync")
            assertEquals(0, changed.unassigned)
            assertEquals(6, changed.row(blue).remaining)
            assertEquals(one, changed.mine())
            assertFailsWith<StationConflict> { repo.apply(second, opening.copy(quantity = 2), palette) { state } }
            val next = send("finish", first, one.id).mine()
            assertEquals(blue, next.color)
            assertEquals(6, next.planned)
        }

    @Test
    fun `skip lasts for five completed local batches including partial batches`() =
        runBlocking {
            state = contest(50, 40)
            repo.apply(first, InflationCommand("settings", batchSize = 2, skipLength = 5), palette) { state }
            val a = send("resume").mine()
            var view = send("skip", first, a.id)
            assertEquals(blue, view.mine().color)
            val b = send("resume", second).mine()
            assertEquals(yellow, b.color)
            send("pause", second)
            send("finish", second, b.id)
            // Keep yellow the largest by increasing the feed while the blue batch is active.
            state = contest(90, 40)
            repeat(5) { step ->
                assertEquals((5 - step).toLong(), view.row(yellow).deferredFor)
                assertEquals(blue, view.mine().color)
                view = repo.apply(first, InflationCommand("finish", view.mine().id, 1), palette) { state }
            }
            assertEquals(yellow, view.mine().color)
            assertEquals(0L, view.row(yellow).deferredFor)
        }

    @Test
    fun `only deferred color waits for explicit restore and ties favor station color`() =
        runBlocking {
            state = contest(4, 5)
            repo.apply(first, InflationCommand("settings", batchSize = 1, skipLength = 2), palette) { state }
            val initial = send("resume").mine()
            assertEquals(blue, initial.color)
            val tied = send("finish", first, initial.id).mine()
            assertEquals(blue, tied.color)
            state = contest(0, 5)
            val waiting = send("skip", first, tied.id)
            assertEquals(0, waiting.active.size)
            assertEquals(2L, waiting.row(blue).deferredFor)
            val restored = repo.apply(first, InflationCommand("restore", color = blue), palette) { state }.mine()
            assertNotEquals(tied.id, restored.id)
            assertEquals(blue, restored.color)
        }

    @Test
    fun `camera evidence in an earlier interval never adds to production or a new batch`() =
        runBlocking {
            state = contest(23, 0)
            val firstBatch = send("resume").mine()
            val after = send("finish", batch = firstBatch.id)
            val next = after.mine()
            DatabaseConfig(directory.resolve("h2")).createConnection().use { connection ->
                val sql = """insert into inflation_observation(event_id, station_id, observed_at, reported_color, batch_id)
                    select ?, ?, started_at, ?, id from inflation_batch where id = ? and ended_at >= started_at"""
                connection.prepareStatement(sql).use { statement ->
                    statement.setObject(1, UUID.randomUUID())
                    statement.setString(2, "helium-01")
                    statement.setString(3, "желтый")
                    statement.setString(4, firstBatch.id)
                    assertEquals(1, statement.executeUpdate())
                    assertFailsWith<SQLIntegrityConstraintViolationException> { statement.executeUpdate() }
                }
                connection.createStatement().use {
                    it.executeUpdate(
                        "insert into inflation_observation(event_id, station_id, observed_at) values(random_uuid(),'helium-01',current_timestamp)",
                    )
                }
            }
            val refreshed = send("sync")
            assertEquals(next, refreshed.mine())
            assertEquals(8, refreshed.mine().planned)
            assertEquals(15, refreshed.undo!!.confirmed)
        }

    @Test
    fun `without a configured operator inflation is disabled`() =
        apiTest(directory) {
            val token = db.tokenFor("operator")
            assertEquals("false", get("/api/info", token).json()["canInflate"].text)
            assertEquals(HttpStatusCode.Forbidden, post("/api/inflation/$first", """{"type":"sync"}""", token).status)
        }

    @Test
    fun `an empty or blank operator list disables inflation even with a legacy login`() {
        val file = directory.resolve("inflation.json")
        file.writeText("""{"operatorLogin":"old","operatorLogins":[]}""")
        assertFalse(InflationAccess.load(directory).enabled)
        file.writeText("""{"operatorLogins":["","  "]}""")
        assertFalse(InflationAccess.load(directory).enabled)
    }

    @Test
    fun `two configured operators can use separate stations after approval`() {
        directory.resolve("inflation.json").writeText("""{"operatorLogins":["station-user","station-two"]}""")
        apiTest(directory) {
            val url = "/api/inflation/$first"
            val body = """{"type":"sync"}"""
            assertEquals("false", get("/api/info").json()["canInflate"].text)
            assertEquals(HttpStatusCode.Unauthorized, post(url, body).status)
            for (other in listOf(db.tokenFor("operator"), db.tokenFor("Station-user", Role.MANAGER))) {
                val info = get("/api/info", other).json()
                assertEquals("true", info["canAccess"].text)
                assertEquals("false", info["canInflate"].text)
                assertEquals(HttpStatusCode.Forbidden, post(url, body, other).status)
                assertEquals(HttpStatusCode.Forbidden, post(url, """{"type":"resume"}""", other).status)
            }
            val id = db.addVolunteer("station-user", Role.PENDING)
            val token = db.token(id)
            assertEquals("false", get("/api/info", token).json()["canInflate"].text)
            assertEquals(HttpStatusCode.Forbidden, post(url, body, token).status)
            val partner = db.tokenFor("station-two")
            assertEquals("true", get("/api/info", partner).json()["canInflate"].text)
            val partnerView = post("/api/inflation/$second", body, partner)
            assertEquals(HttpStatusCode.OK, partnerView.status)
            db.module.volunteerRepository.updateFlags(id, canAccess = true)
            assertEquals("true", get("/api/info", token).json()["canInflate"].text)
            val view = post(url, body, token)
            assertEquals(HttpStatusCode.OK, view.status)
            assertNotEquals(partnerView.json()["number"], view.json()["number"])
            assertEquals(HttpStatusCode.BadRequest, post(url, """{"type":"settings","batchSize":0,"skipLength":5}""", token).status)
            assertEquals(HttpStatusCode.Conflict, post(url, """{"type":"finish","batchId":"stale"}""", token).status)
        }
    }
}
