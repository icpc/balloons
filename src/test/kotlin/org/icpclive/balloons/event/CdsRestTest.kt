package org.icpclive.balloons.event

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.icpclive.balloons.FakeCds
import org.icpclive.balloons.TestDatabase
import org.icpclive.cds.settings.CDSSettings
import org.icpclive.cds.settings.fromFile
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class CdsRestTest {
    @TempDir
    lateinit var directory: Path

    private class ContestApi {
        val resources = ConcurrentHashMap<String, String>()
        val server =
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/api/contests/practice/") { exchange ->
                    val body = resources[exchange.requestURI.path.substringAfterLast('/')]?.toByteArray()
                    exchange.sendResponseHeaders(if (body == null) 503 else 200, body?.size?.toLong() ?: -1)
                    exchange.use { if (body != null) it.responseBody.write(body) }
                }
                start()
            }

        fun awards(vararg teams: String) {
            resources["awards"] = teams.joinToString(prefix = """[{"id":"first-to-solve-A","team_ids":[""", postfix = "]}]") { "\"$it\"" }
        }

        fun color(rgb: String) {
            resources["problems"] = """[{"id":"B","ordinal":1,"label":"B","name":"Problem B","rgb":"$rgb"}]"""
        }
    }

    private class Fixture(
        directory: Path,
        val api: ContestApi,
        scope: CoroutineScope,
    ) {
        private val db = TestDatabase(directory)
        val alice = db.addVolunteer("alice")
        val cds = FakeCds()
        val stream: EventStream
        private var state: State? = null

        init {
            val settings = directory.resolve("settings.json")
            settings.writeText(
                """{"type":"clics","feeds":[{"source":"http://127.0.0.1:${api.server.address.port}/api","contestId":"practice"}]}""",
            )
            val rest = assertNotNull(CdsRest.from(CDSSettings.fromFile(settings) { null }))
            stream = EventStream(db.module.balloonRepository, cds.flow, listOf(Seat("B2", 0.0, 0.0, "North")), rest)
            stream.subscribe(scope) { message -> state = message.state ?: message.event!!.applyTo(checkNotNull(state)) }
            scope.launch { stream.consumeCds() }
        }

        suspend fun until(matches: (State) -> Boolean): State =
            withTimeout(15.seconds) {
                while (state?.let(matches) != true) delay(10)
                checkNotNull(state)
            }
    }

    private fun withContest(block: suspend Fixture.() -> Unit) =
        runBlocking {
            val api = ContestApi()
            try {
                Fixture(directory, api, this).block()
            } finally {
                coroutineContext.cancelChildren()
                api.server.stop(0)
            }
        }

    @Test
    fun `official awards withhold unconfirmed FTS and correct the live queue across REST failures`() =
        withContest {
            cds.contest()
            cds.run("candidate", "t1", "A")
            cds.run("other", "t2", "A")
            until { "other" in it.balloons }
            assertFalse(stream.processCommand(TakeBalloon("candidate"), alice))
            assertFalse(stream.takeBatch(1, "North", alice, "alice"))
            assertTrue(stream.processCommand(TakeBalloon("other"), alice))
            api.color("#800000")
            until { s -> s.contest.problems.any { it.id == "B" && it.color == "#800000" } }

            api.resources.remove("problems")
            api.awards("t2")
            val assigned = until { it.balloons["other"]?.isFTS == true && it.balloons["candidate"]?.isFTS == false }
            assertEquals("#800000", assigned.contest.problems.single { it.id == "B" }.color)
            assertEquals("alice", assigned.balloons.getValue("other").takenBy)
            assertNull(assigned.balloons.getValue("other").batchId)
            assertTrue(stream.processCommand(DeliverBalloon("other"), alice))

            api.resources.remove("awards")
            api.color("#ffff00")
            cds.contest("stale event feed")
            val stale = until { s -> s.contest.name == "stale event feed" && s.contest.problems.any { it.color == "#ffff00" } }
            assertTrue(stale.balloons.getValue("other").isFTS)
            assertFalse(stale.balloons.getValue("candidate").isFTS)

            api.awards("t1")
            val corrected = until { it.balloons["candidate"]?.isFTS == true && it.balloons["other"]?.isFTS == false }
            assertTrue(corrected.balloons.getValue("other").delivered)
            assertEquals("alice", corrected.balloons.getValue("other").takenBy)
            assertTrue(stream.processCommand(TakeBalloon("candidate"), alice))
            cds.run("marker", "t2", "B")
            api.resources["awards"] = """[{"id":"first-to-solve-B","team_ids":["t2"]}]"""
            until { it.balloons["marker"]?.isFTS == true }
            assertTrue(stream.processCommand(DropBalloon("candidate"), alice))
            until { "candidate" !in it.balloons }
            assertFalse(stream.processCommand(TakeBalloon("candidate"), alice))
        }

    @Test
    fun `a missing winner uses its earliest currently accepted submission and merges with a late feed run`() =
        withContest {
            cds.contest()
            cds.run("candidate", "t1", "A")
            cds.contest("preloaded")
            until { it.contest.name == "preloaded" }
            api.resources["submissions"] =
                listOf("rejudged" to 1, "official" to 2, "later" to 3).joinToString(prefix = "[", postfix = "]") { (id, time) ->
                    """{"id":"$id","team_id":"t2","problem_id":"A","contest_time":"0:0$time:00.000"}"""
                }

            fun judgement(
                run: String,
                minute: Int,
                type: String,
            ) =
                """{"id":"$run-$minute","submission_id":"$run","start_time":"2026-12-10T10:00:00Z","start_contest_time":"0:0$minute:01.000","judgement_type_id":"$type"}"""
            api.resources["judgements"] =
                listOf(
                    judgement("rejudged", 1, "yes"),
                    judgement("rejudged", 4, "no"),
                    judgement("official", 2, "yes"),
                    judgement("later", 3, "yes"),
                ).joinToString(prefix = "[", postfix = "]")
            api.resources["judgement-types"] =
                """[{"id":"yes","name":"Solved","solved":true,"penalty":false},{"id":"no","name":"WA","solved":false,"penalty":true}]"""
            api.awards("t2")
            val first = until { it.balloons["official"]?.isFTS == true }
            assertEquals(setOf("candidate", "official"), first.balloons.keys)
            assertEquals(2.minutes, first.balloons.getValue("official").time)
            assertTrue(stream.processCommand(TakeBalloon("official"), alice))

            val judgements = api.resources.getValue("judgements")
            api.resources["judgements"] = "[]"
            api.awards("t1")
            until { it.balloons["candidate"]?.isFTS == true && "official" !in it.balloons }
            api.awards("t2")
            until { it.balloons["candidate"]?.isFTS == false }
            assertFalse(stream.processCommand(TakeBalloon("official"), alice))
            api.resources["judgements"] = judgements
            until { it.balloons["official"]?.isFTS == true }

            cds.run("official", "t2", "A")
            cds.contest("late event")
            val merged = until { it.contest.name == "late event" }
            assertEquals(first.balloons.keys, merged.balloons.keys)
            assertEquals("alice", merged.balloons.getValue("official").takenBy)
            assertTrue(merged.balloons.getValue("official").isFTS)
        }
}
