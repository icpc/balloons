package org.icpclive.balloons.event

import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.runBlocking
import org.icpclive.cds.ContestUpdate
import org.icpclive.cds.RunUpdate
import org.icpclive.cds.api.RunResult
import org.icpclive.clics.events.ContestEvent
import org.icpclive.clics.events.Event
import org.icpclive.clics.events.EventToken
import org.icpclive.clics.events.JudgementEvent
import org.icpclive.clics.events.JudgementTypeEvent
import org.icpclive.clics.events.ProblemEvent
import org.icpclive.clics.events.StateEvent
import org.icpclive.clics.events.SubmissionEvent
import org.icpclive.clics.events.TeamEvent
import org.icpclive.clics.objects.Judgement
import org.icpclive.clics.objects.JudgementType
import org.icpclive.clics.objects.Submission
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import org.icpclive.clics.objects.Contest as ClicsContest
import org.icpclive.clics.objects.Problem as ClicsProblem
import org.icpclive.clics.objects.State as ClicsState
import org.icpclive.clics.objects.Team as ClicsTeam

class ClicsReconnectTest {
    private val history = ClicsHistory()
    private val start = Instant.parse("2026-12-12T07:00:00Z")

    private fun token(n: Int) = EventToken("live-cds-$n")

    private val header =
        listOf(
            ContestEvent(token(1), ClicsContest("contest", "Test", duration = 5.hours)),
            StateEvent(token(2), ClicsState(started = start)),
            ProblemEvent("A", token(3), ClicsProblem("A", ordinal = 0, label = "A", name = "Red", rgb = "#fe0000")),
            JudgementTypeEvent("AC", token(4), JudgementType("AC", "Accepted", solved = true, penalty = false)),
            JudgementTypeEvent("WA", token(5), JudgementType("WA", "Wrong", solved = false, penalty = true)),
            TeamEvent("one", token(6), ClicsTeam("one", "One")),
            TeamEvent("two", token(7), ClicsTeam("two", "Two")),
        )

    private fun submission(
        n: Int,
        id: String = "one",
    ) = SubmissionEvent(id, token(n), Submission(id, teamId = id, problemId = "A", contestTime = 1.minutes))

    private fun result(
        n: Int,
        id: String = "one",
        verdict: String? = "AC",
    ) = JudgementEvent(id, token(n), Judgement(id, id, 1.minutes, start + 1.minutes, judgementTypeId = verdict))

    // A null element is the gap between a full replay and live traffic.
    private suspend fun connect(vararg events: Event?): List<RunUpdate> {
        val updates = mutableListOf<ContestUpdate>()
        assertFalse(history.consume((header + events).asFlow()) { updates.add(it) })
        return updates.filterIsInstance<RunUpdate>()
    }

    @Test
    fun `a compacted history reuses old tokens for live solves without replaying unchanged submissions`() =
        runBlocking {
            val first = connect(submission(8), result(9, verdict = null), submission(10), result(11), null)
            assertEquals("one", first.single().newInfo.id.value)
            val second = connect(submission(8), result(9), null, submission(10, "two"), result(11, "two"), result(11, "two", "WA"))
            assertEquals("two", second.last().newInfo.id.value)
            assertTrue((second.last().newInfo.result as RunResult.ICPC).verdict.isAccepted)
            assertTrue(second.all { it.newInfo.id.value == "two" })
            assertTrue(connect(submission(8), result(9), submission(10, "two"), result(11, "two"), null).isEmpty())
        }

    @Test
    fun `partial replay cannot recall a solve and a full replay applies a rejudge once`() =
        runBlocking {
            connect(submission(8), result(9), null)
            assertTrue(connect(submission(8), result(9, verdict = "WA")).isEmpty())
            assertTrue(connect(null).isEmpty())
            assertTrue(connect(submission(8), result(9, verdict = null), result(10), null).isEmpty())
            val rejudged = connect(submission(8), result(9, verdict = "WA"), null).single()
            assertFalse((rejudged.newInfo.result as RunResult.ICPC).verdict.isAccepted)
            assertTrue(connect(submission(8), result(9, verdict = "WA"), null).isEmpty())
        }

    @Test
    fun `an explicit deletion on a fresh connection withdraws an old submission`() =
        runBlocking {
            connect(submission(8), result(9), null)
            val deleted = connect(SubmissionEvent("one", token(8), null), null).single().newInfo
            assertTrue(deleted.isHidden)
            assertTrue(deleted.result is RunResult.InProgress)
            assertFalse(connect(submission(8), result(9), null).single().newInfo.isHidden)
        }

    @Test
    fun `end of updates flushes the replay and stops reconnection`() =
        runBlocking {
            val end = start + 5.hours
            val final = StateEvent(token(10), ClicsState(started = start, ended = end, endOfUpdates = end))
            val events = header + listOf(submission(8), result(9), final, submission(11, "two"))
            val updates = mutableListOf<ContestUpdate>()
            assertTrue(history.consume(events.asFlow()) { updates.add(it) })
            assertEquals("one", updates.filterIsInstance<RunUpdate>().single().newInfo.id.value)
        }
}
