package org.icpclive.balloons.event

import io.ktor.client.plugins.websocket.webSocket
import io.ktor.http.HttpStatusCode
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.icpclive.balloons.Api
import org.icpclive.balloons.admin.Role
import org.icpclive.balloons.apiTest
import org.icpclive.balloons.inflation.InflationCommand
import org.icpclive.balloons.inflation.InflationView
import org.icpclive.balloons.json
import org.icpclive.balloons.next
import org.icpclive.balloons.text
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class BatchAvailabilityApiTest {
    @TempDir lateinit var directory: Path
    private val availability = "/api/batches/availability"

    private fun replay(): DemoReplay {
        val teams = (1..6).map { Team("team$it", "$it", "Team $it", "spb") }
        val seats = teams.mapIndexed { index, team -> Seat(team.displayName, index.toDouble(), 0.0, team.hall) }
        val contest = Contest("Delivery", teams, listOf(Problem("A", "A", "A", "#ff0000")), seats)
        val runs = teams.map { Balloon(it.id, false, it.id, "A", Duration.ZERO) }
        return DemoReplay(State(contest, runs.associateBy { it.runId }))
    }

    private suspend fun Api.waitForReplay(token: String) =
        withTimeout(10.seconds) {
            while (get("/api/demo-replay", token).json()["released"].text != "6") delay(10)
        }

    private suspend fun Api.checkAvailable(
        expected: Int,
        token: String,
    ) {
        val result = get("$availability?hall=spb", token).json()
        assertEquals("spb", result["hall"].text)
        assertEquals(expected.toString(), result["count"].text)
    }

    @Test
    fun `carrier can take available stock then add confirmed production deliver and return`() {
        directory.resolve("inflation.json").writeText("""{"operatorLogin":"operator"}""")
        apiTest(directory, demoReplay = replay()) {
            val operator = db.tokenFor("operator")
            val runner = db.tokenFor("runner")
            val stationPath = "/api/inflation/${UUID.randomUUID()}"

            suspend fun station(command: InflationCommand): InflationView {
                val reply = post(stationPath, Json.encodeToString(command), operator)
                assertEquals(HttpStatusCode.OK, reply.status)
                return Json.decodeFromJsonElement(InflationView.serializer(), reply.json())
            }
            waitForReplay(runner)
            checkAvailable(0, runner)
            station(InflationCommand("stock", color = "#ff0000", expected = 0, quantity = 3))
            val inflating = station(InflationCommand("resume")).active.single()
            checkAvailable(3, runner)
            assertEquals(HttpStatusCode.NoContent, post("/api/batches", """{"hall":"spb","count":5}""", runner).status)
            checkAvailable(0, runner)

            client.webSocket("/api/balloons") {
                send(runner)
                val state = Json.decodeFromString<State>((incoming.next() as Frame.Text).readText())
                val taken = state.balloons.values.filter { it.takenBy == "runner" }
                assertEquals(3, taken.size)
                val batchId = assertNotNull(taken.map { it.batchId }.distinct().single())
                station(InflationCommand("finish", batchId = inflating.id, quantity = 1))
                checkAvailable(1, runner)
                val noHall = """{"count":1,"hall":null,"batchId":"$batchId","expectedSize":3}"""
                assertEquals(HttpStatusCode.BadRequest, post("/api/batches", noHall, runner).status)
                checkAvailable(1, runner)
                val add = """{"hall":"spb","count":5,"batchId":"$batchId","expectedSize":3}"""
                assertEquals(HttpStatusCode.NoContent, post("/api/batches", add, runner).status)
                val place = state.contest.teams.single { it.id == taken.first().teamId }.displayName
                val path = "/api/batches/$batchId"
                val previous = Json.encodeToString(taken.associate { it.runId to it.pickupId })
                val stale = """{"expectedItems":$previous}"""
                assertEquals(HttpStatusCode.Conflict, post("$path/deliver", stale, runner).status)
                assertEquals(HttpStatusCode.Conflict, post("$path/return", stale, runner).status)
                val staleStop = """{"place":"$place","hall":"spb","expectedItems":{}}"""
                assertEquals(HttpStatusCode.Conflict, post("$path/deliver-stop", staleStop, runner).status)
                assertEquals(HttpStatusCode.NoContent, post("$path/deliver-stop", """{"place":"$place","hall":"spb"}""", runner).status)
                checkAvailable(0, runner)
                assertEquals(HttpStatusCode.NoContent, post("$path/return", "{}", runner).status)
                checkAvailable(3, runner)
            }
            client.webSocket("/api/balloons") {
                send(runner)
                val state = Json.decodeFromString<State>((incoming.next() as Frame.Text).readText())
                val run = state.balloons.values.first { it.takenBy == null }
                send(Json.encodeToString<Command>(TakeBalloon(run.runId)))
                val event = Json.decodeFromString<Event>((incoming.next() as Frame.Text).readText()) as BalloonUpdated
                assertEquals("runner", event.balloon.takenBy)
                checkAvailable(2, runner)
            }
        }
    }

    @Test
    fun `losing one of five releases the request without returning the missing unit to stock`() {
        directory.resolve("inflation.json").writeText("""{"operatorLogins":["one","two"]}""")
        apiTest(directory, demoReplay = replay()) {
            val operator = db.tokenFor("one")
            val runner = db.tokenFor("runner")
            val other = db.tokenFor("other")
            val station = "/api/inflation/${UUID.randomUUID()}"
            val loss = "/api/balloons/loss"
            waitForReplay(runner)

            suspend fun carried(): List<Balloon> {
                var result = emptyList<Balloon>()
                client.webSocket("/api/balloons") {
                    send(runner)
                    val state = Json.decodeFromString<State>((incoming.next() as Frame.Text).readText())
                    result = state.balloons.values.filter { it.takenBy == "runner" && !it.delivered }
                }
                return result
            }

            val opening = """{"type":"stock","color":"#FE0000","expected":0,"quantity":5}"""
            assertEquals(HttpStatusCode.OK, post(station, opening, operator).status)
            val pickup = """{"count":5,"hall":"spb"}"""
            assertEquals(HttpStatusCode.NoContent, post("/api/batches", pickup, runner).status)
            val held = carried()
            assertEquals(5, held.size)
            val one = held.first()
            val batch = assertNotNull(one.batchId)
            val request = """{"runId":"${one.runId}","pickupId":"${assertNotNull(one.pickupId)}"}"""
            val original = Json.encodeToString(held.associate { it.runId to it.pickupId })
            val staleBody = """{"expectedItems":$original}"""
            assertEquals(HttpStatusCode.Conflict, post(loss, request, other).status)
            assertEquals(HttpStatusCode.NoContent, post(loss, request, runner).status)
            assertEquals(HttpStatusCode.Conflict, post(loss, request, runner).status)
            assertEquals(4, carried().size)
            checkAvailable(0, runner)
            assertEquals(HttpStatusCode.Conflict, post("/api/batches/$batch/deliver", staleBody, runner).status)
            val response = post(station, """{"type":"sync"}""", db.tokenFor("two"))
            val red = Json.decodeFromJsonElement(InflationView.serializer(), response.json()).colors.single { it.lost == 1L }
            assertEquals(0L, red.free)
            assertEquals(2, red.remaining)
            assertEquals(5, red.stock)
            assertEquals(HttpStatusCode.NoContent, post("/api/batches/$batch/return", "{}", runner).status)
            checkAvailable(4, runner)
            assertEquals(HttpStatusCode.NoContent, post("/api/batches", pickup, runner).status)
            assertEquals(4, carried().size)
            assertEquals(HttpStatusCode.Conflict, post(loss, request, runner).status)
            assertEquals(4, carried().size)
        }
    }

    @Test
    fun `two carriers compete for one physical balloon`() {
        directory.resolve("inflation.json").writeText("""{"operatorLogin":"operator"}""")
        apiTest(directory, demoReplay = replay()) {
            val runners = listOf(db.tokenFor("alice"), db.tokenFor("bob"))
            waitForReplay(runners.first())
            val response =
                post(
                    "/api/inflation/${UUID.randomUUID()}",
                    """{"type":"stock","color":"#ff0000","expected":0,"quantity":1}""",
                    db.tokenFor("operator"),
                )
            assertEquals(HttpStatusCode.OK, response.status)
            val body = """{"hall":"spb","count":1}"""
            val results = coroutineScope { runners.map { async { post("/api/batches", body, it).status } }.awaitAll() }
            assertEquals(setOf(HttpStatusCode.NoContent, HttpStatusCode.Conflict), results.toSet())
            checkAvailable(0, runners.first())
        }
    }

    @Test
    fun `approved carriers can read availability without a configured station`() =
        apiTest(directory, demoReplay = replay()) {
            val runner = db.tokenFor("runner")
            waitForReplay(runner)
            assertEquals(HttpStatusCode.Unauthorized, get(availability).status)
            assertEquals(HttpStatusCode.Forbidden, get(availability, db.tokenFor("pending", Role.PENDING)).status)
            assertEquals(HttpStatusCode.BadRequest, get(availability, runner).status)
            assertEquals(HttpStatusCode.BadRequest, post("/api/batches", """{"count":1}""", runner).status)
            for (hall in listOf("", "all", "null", "*")) {
                assertEquals(HttpStatusCode.BadRequest, get("$availability?hall=$hall", runner).status)
                assertEquals(HttpStatusCode.BadRequest, post("/api/batches", """{"count":1,"hall":"$hall"}""", runner).status)
            }
            checkAvailable(6, runner)
            assertEquals("0", get("$availability?hall=other", runner).json()["count"].text)
        }
}
