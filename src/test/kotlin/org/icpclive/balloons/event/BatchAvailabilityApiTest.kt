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
        val result = get(availability, token).json()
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
            assertEquals(HttpStatusCode.NoContent, post("/api/batches", """{"count":5}""", runner).status)
            checkAvailable(0, runner)

            client.webSocket("/api/balloons") {
                send(runner)
                val state = Json.decodeFromString<State>((incoming.next() as Frame.Text).readText())
                val taken = state.balloons.values.filter { it.takenBy == "runner" }
                assertEquals(3, taken.size)
                val batchId = assertNotNull(taken.map { it.batchId }.distinct().single())
                station(InflationCommand("finish", batchId = inflating.id, quantity = 1))
                checkAvailable(1, runner)
                val add = """{"count":5,"batchId":"$batchId","expectedSize":3}"""
                assertEquals(HttpStatusCode.NoContent, post("/api/batches", add, runner).status)
                val place = state.contest.teams.single { it.id == taken.first().teamId }.displayName
                val path = "/api/batches/$batchId"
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
            val results = coroutineScope { runners.map { async { post("/api/batches", """{"count":1}""", it).status } }.awaitAll() }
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
            checkAvailable(6, runner)
            assertEquals("0", get("$availability?hall=other", runner).json()["count"].text)
        }
}
