package org.icpclive.balloons

import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.http.HttpStatusCode
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.icpclive.balloons.admin.Role
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

class WebSocketTest {
    @TempDir
    lateinit var directory: Path

    private suspend fun DefaultClientWebSocketSession.nextMessage(): JsonObject = (incoming.next() as Frame.Text).readText().toJson()

    private suspend fun DefaultClientWebSocketSession.takeBalloon(runId: String) = send("""{"type": "takeBalloon", "runId": "$runId"}""")

    /** Authenticates and consumes the initial state. */
    private suspend fun DefaultClientWebSocketSession.authenticate(token: String): JsonObject {
        send(token)
        return nextMessage()
    }

    private val JsonObject.balloon get() = getValue("balloon").jsonObject

    @Test
    fun `invalid token is denied`() =
        apiTest(directory) {
            client.webSocket("/api/balloons") {
                send("garbage")

                assertEquals("access denied", nextMessage()["error"].text)
            }
        }

    @Test
    fun `pending user is denied`() =
        apiTest(directory) {
            val token = db.tokenFor("newbie", Role.PENDING)
            client.webSocket("/api/balloons") {
                send(token)

                assertEquals("access denied", nextMessage()["error"].text)
            }
        }

    @Test
    fun `volunteer receives the state and then balloon events`() =
        apiTest(directory) {
            val token = db.tokenFor("alice")
            cds.contest("Finals")
            client.webSocket("/api/balloons") {
                val state = authenticate(token)
                assertEquals("Finals", state.getValue("contest").jsonObject["name"].text)
                assertEquals(JsonObject(emptyMap()), state["balloons"])

                cds.run("r1", team = "t1", problem = "A")
                val event = nextMessage()
                assertEquals("balloonUpdated", event["type"].text)
                assertEquals(
                    listOf("r1", "t1", "A", "true", "60000", null, "false"),
                    listOf("runId", "teamId", "problemId", "isFTS", "time", "takenBy", "delivered").map { event.balloon[it].text },
                )
            }
        }

    @Test
    fun `reconnected volunteer sees existing balloons in the state`() =
        apiTest(directory) {
            val token = db.tokenFor("alice")
            cds.contest()
            cds.run("r1", team = "t1", problem = "A")
            client.webSocket("/api/balloons") {
                send(token)
                // The state may arrive before the run is processed, in that case the run follows as an event.
                val first = nextMessage()
                val balloons = first["balloons"]?.jsonObject
                if (balloons.isNullOrEmpty()) {
                    assertEquals("r1", nextMessage().balloon["runId"].text)
                } else {
                    assertEquals(setOf("r1"), balloons.keys)
                }
            }
            client.webSocket("/api/balloons") {
                assertEquals(setOf("r1"), authenticate(token).getValue("balloons").jsonObject.keys)
            }
        }

    @Test
    fun `commands are broadcast to everyone and conflicts are reported to the sender`() =
        apiTest(directory) {
            val alice = db.tokenFor("alice")
            val bob = db.tokenFor("bob")
            cds.contest()
            client.webSocket("/api/balloons") {
                val aliceSocket = this
                aliceSocket.authenticate(alice)
                client.webSocket("/api/balloons") {
                    val bobSocket = this
                    bobSocket.authenticate(bob)
                    cds.run("r1", team = "t1", problem = "A")
                    aliceSocket.nextMessage()
                    bobSocket.nextMessage()

                    aliceSocket.takeBalloon("r1")
                    assertEquals("alice", aliceSocket.nextMessage().balloon["takenBy"].text)
                    assertEquals("alice", bobSocket.nextMessage().balloon["takenBy"].text)

                    bobSocket.takeBalloon("r1")
                    assertEquals("command failed", bobSocket.nextMessage()["error"].text)
                    bobSocket.send("""{"type":"deliverBalloon","runId":"r1","onBehalfOf":"alice"}""")
                    assertEquals("command failed", bobSocket.nextMessage()["error"].text)

                    aliceSocket.send("""{"type": "deliverBalloon", "runId": "r1"}""")
                    assertEquals("true", bobSocket.nextMessage().balloon["delivered"].text)
                    // Alice got only the delivery: bob's failure was not sent to her.
                    assertEquals("true", aliceSocket.nextMessage().balloon["delivered"].text)
                }
            }
        }

    @Test
    fun `manager can confirm a delivery for the carrier and both see the original carrier`() =
        apiTest(directory) {
            val alice = db.tokenFor("alice")
            val manager = db.tokenFor("manager", Role.MANAGER)
            cds.contest()
            client.webSocket("/api/balloons") {
                val carrier = this
                carrier.authenticate(alice)
                client.webSocket("/api/balloons") {
                    authenticate(manager)
                    cds.run("r1", team = "t1", problem = "A")
                    carrier.nextMessage()
                    nextMessage()
                    carrier.takeBalloon("r1")
                    carrier.nextMessage()
                    val taken = nextMessage().balloon
                    assertEquals("alice", taken["takenBy"].text)

                    send("""{"type":"deliverBalloon","runId":"r1","onBehalfOf":"alice"}""")
                    val delivered = nextMessage().balloon
                    assertEquals("true", delivered["delivered"].text)
                    assertEquals("alice", delivered["takenBy"].text)
                    assertEquals(delivered, carrier.nextMessage().balloon)
                }
            }
        }

    @Test
    fun `duplicate reports are shared separately and only managers can resolve them`() =
        apiTest(directory) {
            val alice = db.tokenFor("alice")
            val manager = db.tokenFor("manager", Role.MANAGER)
            val request = """{"teamId":"t1","color":"#FF0000FF"}"""
            val path = "/api/duplicates"
            cds.contest()
            client.webSocket("/api/balloons") {
                val initial = authenticate(manager)
                assertEquals(0, initial.getValue("duplicates").jsonArray.size)
                val colors = initial.getValue("contest").jsonObject.getValue("balloonColors").jsonArray
                val red = colors.single { it.jsonObject["en"].text == "Red" }.jsonObject
                assertEquals("A", red.getValue("problems").jsonArray.single().text)
                cds.run("r1", team = "t1", problem = "A")
                val balloon = nextMessage().balloon
                assertEquals(HttpStatusCode.Unauthorized, post(path, request).status)
                assertEquals(HttpStatusCode.Forbidden, post(path, request, db.tokenFor("pending", Role.PENDING)).status)
                assertEquals(HttpStatusCode.BadRequest, post(path, request.replace("t1", "t3"), alice).status)
                assertEquals(HttpStatusCode.BadRequest, post(path, request.replace("#FF0000FF", "#123456"), alice).status)
                assertEquals(HttpStatusCode.Created, post(path, request, alice).status)
                val event = nextMessage()
                assertEquals("duplicatesUpdated", event["type"].text)
                val report = event.getValue("duplicates").jsonArray.single().jsonObject
                assertEquals("alice", report["reportedBy"].text)
                assertEquals("t1", report["teamId"].text)
                assertEquals(red["hex"], report["color"])
                assertEquals(HttpStatusCode.Conflict, post(path, request.replace("#FF0000FF", red["hex"].text!!), manager).status)
                client.webSocket("/api/balloons") {
                    val snapshot = authenticate(alice)
                    assertEquals(event["duplicates"], snapshot["duplicates"])
                    assertEquals(balloon, snapshot.getValue("balloons").jsonObject["r1"])
                }

                val resolve = "$path/${report["id"].text}/resolve"
                assertEquals(HttpStatusCode.Forbidden, post(resolve, "", alice).status)
                assertEquals(HttpStatusCode.NoContent, post(resolve, "", manager).status)
                assertEquals(0, nextMessage().getValue("duplicates").jsonArray.size)
                assertEquals(HttpStatusCode.Created, post(path, request, alice).status)
                assertEquals(HttpStatusCode.NotFound, post(resolve, "", manager).status)
                assertEquals(1, nextMessage().getValue("duplicates").jsonArray.size)
            }
        }

    @Test
    fun `one submission publishes all new colors together and leaves existing reports intact`() =
        apiTest(directory) {
            val alice = db.tokenFor("alice")
            val bob = db.tokenFor("bob")
            val path = "/api/duplicates"
            val request = """{"teamId":"t1","colors":["#ff0000","#0000ff","#94161b"]}"""
            cds.contest()
            client.webSocket("/api/balloons") {
                authenticate(bob)
                assertEquals(HttpStatusCode.BadRequest, post(path, """{"teamId":"t1","colors":[]}""", alice).status)
                assertEquals(HttpStatusCode.BadRequest, post(path, request.replace("#0000ff", "#123456"), alice).status)
                assertEquals(emptyList(), db.module.balloonRepository.duplicateReports())

                val created = post(path, request, alice)
                assertEquals(HttpStatusCode.Created, created.status)
                assertEquals("""{"added":2,"alreadyOpen":0}""".toJson(), created.json())
                val first = nextMessage().getValue("duplicates").jsonArray
                assertEquals(listOf("#94161b", "#1f51c6"), first.map { it.jsonObject["color"].text })
                assertEquals(HttpStatusCode.Conflict, post(path, request, bob).status)

                val mixed = post(path, request.replace("#0000ff", "#ffff00"), bob)
                assertEquals(HttpStatusCode.Created, mixed.status)
                assertEquals("""{"added":1,"alreadyOpen":1}""".toJson(), mixed.json())
                val reports = nextMessage().getValue("duplicates").jsonArray
                assertEquals(first.toList(), reports.take(2))
                assertEquals(listOf("alice", "alice", "bob"), reports.map { it.jsonObject["reportedBy"].text })
                assertEquals("#f2df3c", reports.last().jsonObject["color"].text)
            }
        }

    @Test
    fun `dropped balloon becomes free again`() =
        apiTest(directory) {
            val token = db.tokenFor("alice")
            cds.contest()
            client.webSocket("/api/balloons") {
                authenticate(token)
                cds.run("r1", team = "t1", problem = "A")
                nextMessage()

                takeBalloon("r1")
                assertEquals("alice", nextMessage().balloon["takenBy"].text)
                send("""{"type": "dropBalloon", "runId": "r1"}""")
                assertNull(nextMessage().balloon["takenBy"].text)
            }
        }

    @Test
    fun `command for an unknown run fails`() =
        apiTest(directory) {
            val token = db.tokenFor("alice")
            cds.contest()
            client.webSocket("/api/balloons") {
                authenticate(token)

                takeBalloon("nope")
                assertEquals("command failed", nextMessage()["error"].text)
            }
        }

    @Test
    fun `malformed command closes the connection`() =
        apiTest(directory) {
            val token = db.tokenFor("alice")
            cds.contest()
            client.webSocket("/api/balloons") {
                authenticate(token)

                send("""{"type": "stealBalloon", "runId": "r1"}""")
                val next = withContext(Dispatchers.Default) { withTimeout(10.seconds) { incoming.receiveCatching() } }
                assertNull(next.getOrNull())
            }
        }
}
