package org.icpclive.balloons.event

import org.icpclive.cds.api.ContestInfo
import org.icpclive.cds.api.ContestResultType
import org.icpclive.cds.api.toProblemId
import org.icpclive.cds.api.toTeamId
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** Feed candidates retain their original FTS flag so an unconfirmed first solve can be held. */
internal class AwardResults {
    private data class Recovered(
        val balloon: Balloon,
        val wasWinner: Boolean,
        val checked: TimeMark = TimeSource.Monotonic.markNow(),
    )

    private var winners: Map<String, Set<String>> = emptyMap()
    private val feed = mutableMapOf<String, Balloon>()
    private val recovered = mutableMapOf<TeamProblem, Recovered>()
    private val hiddenRuns = mutableSetOf<String>()
    private var contest: ContestInfo? = null
    private val revisions = mutableMapOf<TeamProblem, Long>()

    fun setContest(info: ContestInfo) {
        contest = info
    }

    fun updateRun(
        id: String,
        key: TeamProblem,
        candidate: Balloon?,
        hidden: Boolean,
    ): Set<TeamProblem> {
        val previous = feed.remove(id)
        if (candidate != null) feed[id] = candidate
        val visibilityChanged = if (hidden) hiddenRuns.add(id) else hiddenRuns.remove(id)
        val replacesRecovery = recovered[key]?.balloon?.runId == id
        if (replacesRecovery) recovered.remove(key)
        val changed = setOfNotNull(previous?.teamProblem, key)
        for (pair in changed) revisions[pair] = (revisions[pair] ?: 0L) + 1
        return if (previous != candidate || visibilityChanged || replacesRecovery) changed else emptySet()
    }

    fun setWinners(next: Map<String, Set<String>>): Set<TeamProblem> {
        val previous = winners
        if (previous == next) return emptySet()
        winners = next
        return (feed.values.map { it.teamProblem } + recovered.keys).filterTo(mutableSetOf()) {
            previous[it.problemId] != next[it.problemId]
        }
    }

    private fun isWinner(key: TeamProblem) = key.teamId in winners[key.problemId].orEmpty()

    fun pending(balloon: Balloon) = balloon.isFTS && winners[balloon.problemId].isNullOrEmpty()

    fun candidates(keys: Set<TeamProblem>): Map<TeamProblem, Balloon> =
        (feed.values.asSequence() + recovered.values.asSequence().map { it.balloon }.filter(::visibleRecovery))
            .filter { it.teamProblem in keys }
            .groupBy { it.teamProblem }
            .mapValues { (key, runs) ->
                val first = runs.minWith(compareBy({ it.time }, { it.runId }))
                if (pending(first)) first else first.copy(isFTS = isWinner(key))
            }

    fun recoveriesToRefresh(next: Map<String, Set<String>>): Map<TeamProblem, Long> {
        val info = contest ?: return emptyMap()
        if (info.resultType != ContestResultType.ICPC) return emptyMap()
        val known = feed.values.mapTo(mutableSetOf()) { it.teamProblem }
        val missing =
            next.flatMap { (problem, teams) -> teams.map { TeamProblem(it, problem) } }
                .filter { it !in known && it !in recovered && visibleTeamProblem(info, it) }
        // A REST-only solve can be rejudged without the feed ever seeing it. Avoid reloading all judgements on every poll.
        val due =
            recovered.filter { (key, solve) ->
                solve.wasWinner != (key.teamId in next[key.problemId].orEmpty()) || solve.checked.elapsedNow() >= 1.minutes
            }
        return (missing + due.keys)
            .associateWith { revisions[it] ?: 0L }
    }

    fun applyRecovery(
        request: Map<TeamProblem, Long>,
        accepted: Map<TeamProblem, Balloon>,
    ): Set<TeamProblem> {
        val changed = mutableSetOf<TeamProblem>()
        for ((key, revision) in request) {
            if ((revisions[key] ?: 0L) != revision) continue // The feed updated this solve during the HTTP request.
            val current = accepted[key]?.takeIf(::visibleRecovery)
            if (current != recovered[key]?.balloon) changed += key
            if (current == null) recovered.remove(key) else recovered[key] = Recovered(current, isWinner(key))
        }
        return changed
    }

    val recoveredKeys: Set<TeamProblem> get() = recovered.keys

    private fun visibleTeamProblem(
        info: ContestInfo,
        key: TeamProblem,
    ) = info.teams[key.teamId.toTeamId()]?.isHidden == false && info.problems[key.problemId.toProblemId()]?.isHidden == false

    private fun visibleRecovery(balloon: Balloon): Boolean {
        val info = contest ?: return false
        return balloon.runId !in hiddenRuns &&
            visibleTeamProblem(info, balloon.teamProblem) &&
            balloon.time <= (info.freezeTime ?: info.contestLength) && balloon.time <= info.contestLength
    }
}
