package org.icpclive.balloons.event

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel.Factory.UNLIMITED
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.icpclive.balloons.db.BalloonRepository
import org.icpclive.balloons.db.tables.references.BALLOON
import org.icpclive.balloons.db.tables.references.VOLUNTEER
import org.icpclive.cds.ContestUpdate
import org.icpclive.cds.InfoUpdate
import org.icpclive.cds.RunUpdate
import org.icpclive.cds.api.ContestInfo
import org.icpclive.cds.api.RunInfo
import org.icpclive.cds.api.RunResult
import java.util.UUID

class EventStream(
    private val balloonRepository: BalloonRepository,
    private val cds: Flow<ContestUpdate>,
    seats: List<Seat> = emptyList(),
    private val rest: CdsRest? = null,
) {
    private val seats = seats.withRows()
    private val awards = rest?.let { AwardResults() }
    private var feedContest = Contest("", emptyList(), emptyList())
    private var colors = emptyMap<String, String>()

    // We maintain current [state] of the contest, and [eventFlow] with updates to that state.
    // When new subscriber arrives, they receive state at the time of connection, and all subsequent updates.
    // To avoid locking by slow clients, we extend buffer capacity of the flow. It may eat RAM.
    //
    // You should never emit manually to [eventFlow] or update [state]. Always use [publish] while holding [mutex],
    // and hold it across the whole read-DB-write sequence so a slower command can't publish a stale snapshot.
    @Volatile
    private var state: State = State(Contest("", listOf(), listOf()), mapOf())
    private val eventFlow = MutableSharedFlow<Pair<State, Event?>>(replay = 1, extraBufferCapacity = Int.MAX_VALUE)

    private val mutex = Mutex()

    suspend fun consumeCds() =
        coroutineScope {
            rest?.let { launch { it.poll(this@EventStream) } }
            cds.buffer(capacity = UNLIMITED).collect { event ->
                when (event) {
                    is RunUpdate -> {
                        processRun(event.newInfo)
                    }

                    is InfoUpdate -> {
                        processContestInfo(event.newInfo)
                    }

                    else -> {}
                }
            }
        }

    fun subscribe(
        scope: CoroutineScope,
        process: suspend (ClientMessage) -> Unit,
    ): Job =
        scope.launch {
            var hasState = false
            eventFlow.collect { (state, event) ->
                if (!hasState || event == null) {
                    process(ClientMessage(state = state))
                    hasState = true
                } else {
                    process(ClientMessage(event = event))
                }
            }
        }

    /**
     * @return `true` if command succeeded, `false` otherwise (in case of concurrent modification, etc.)
     */
    suspend fun processCommand(
        command: Command,
        volunteerId: Long,
    ): Boolean {
        if (command !is BalloonCommand) {
            throw NotImplementedError("${command::class.qualifiedName} command is not supported yet")
        }

        return mutex.withLock {
            val balloon = state.balloons[command.runId] ?: return false

            val commandResult =
                when (command) {
                    is TakeBalloon -> reserveBalloon(balloon, volunteerId)
                    is DropBalloon -> balloonRepository.dropBalloon(balloon, volunteerId)
                    is DeliverBalloon -> balloonRepository.deliverBalloon(balloon, volunteerId)
                }

            if (!commandResult) {
                return false
            }

            val newBalloon = balloon.withDelivery(keepBatch = awards?.pending(balloon) == true)

            if (balloon != newBalloon) {
                publishDelivery(newBalloon)
            }

            true
        }
    }

    private suspend fun reserveBalloon(
        balloon: Balloon,
        volunteerId: Long,
    ): Boolean {
        if (balloon.isFTS || seats.isEmpty() || balloon.takenBy != null || balloon.delivered) {
            return balloonRepository.reserveBalloon(balloon, volunteerId)
        }
        return balloonRepository.changeBatch(listOf(balloon), volunteerId, activeOrNewBatch(volunteerId), deliver = false)
    }

    private suspend fun activeOrNewBatch(volunteerId: Long): String =
        balloonRepository.activeBatchId(volunteerId) ?: UUID.randomUUID().toString()

    suspend fun takeBatch(
        count: Int,
        hall: String?,
        volunteerId: Long,
        login: String,
        batchId: String? = null,
        expectedSize: Int = 0,
    ): Boolean =
        mutex.withLock {
            val active = state.balloons.values.filter { it.batchId != null && it.takenBy == login && !it.delivered }
            if (count <= 0 || active.size != expectedSize || active.firstOrNull()?.batchId != batchId) return false
            val balloons = state.selectBatch(count, hall, active)
            changeBatch(balloons, volunteerId, login, batchId ?: activeOrNewBatch(volunteerId), deliver = false)
        }

    suspend fun deliverBatch(
        batchId: String,
        volunteerId: Long,
        login: String,
        stop: DeliveryStop? = null,
    ): Boolean =
        mutex.withLock {
            val teams = state.contest.teams.associateBy { it.id }
            val balloons =
                state.balloons.values.filter { balloon ->
                    val team = teams[balloon.teamId]
                    val atStop = stop == null || (stop.place == (team?.displayName ?: balloon.teamId) && stop.hall == team?.hall)
                    atStop && balloon.batchId == batchId && balloon.takenBy == login && !balloon.delivered
                }
            changeBatch(balloons, volunteerId, login, batchId, deliver = true)
        }

    suspend fun returnBatch(
        batchId: String,
        volunteerId: Long,
        login: String,
    ): Boolean =
        mutex.withLock {
            withContext(NonCancellable) {
                val balloons = state.balloons.values.filter { it.batchId == batchId && it.takenBy == login && !it.delivered }
                if (balloons.isEmpty() || !balloonRepository.returnBatch(balloons, batchId, volunteerId)) return@withContext false
                for (balloon in balloons) {
                    publishDelivery(balloon.copy(takenBy = null, batchId = null))
                }
                true
            }
        }

    private suspend fun publishDelivery(balloon: Balloon) {
        if (awards?.pending(balloon) == true && balloon.takenBy == null && !balloon.delivered) {
            publish(BalloonDeleted(balloon.runId))
        } else {
            publish(BalloonUpdated(balloon))
        }
    }

    private suspend fun changeBatch(
        balloons: List<Balloon>,
        volunteerId: Long,
        login: String,
        batchId: String,
        deliver: Boolean,
    ): Boolean =
        withContext(NonCancellable) {
            if (balloons.isEmpty() || !balloonRepository.changeBatch(balloons, volunteerId, batchId, deliver)) return@withContext false
            for (balloon in balloons) {
                publish(BalloonUpdated(balloon.copy(takenBy = login, batchId = batchId, delivered = deliver)))
            }
            true
        }

    private suspend fun processContestInfo(contestInfo: ContestInfo) =
        mutex.withLock {
            feedContest = Contest(contestInfo).copy(seats = seats)
            publishContest()
            awards?.let {
                it.setContest(contestInfo)
                reconcile(it, it.recoveredKeys)
            }
        }

    internal suspend fun updateColors(next: Map<String, String>) =
        mutex.withLock {
            if (colors == next) return@withLock
            colors = next
            publishContest()
        }

    private suspend fun publishContest() {
        val problems =
            feedContest.problems.map { problem ->
                colors[problem.id]?.let { problem.copy(color = it) } ?: problem
            }
        val next = if (problems == feedContest.problems) feedContest else feedContest.copy(problems = problems)
        if (next != state.contest) publish(ContestUpdated(next))
    }

    internal suspend fun recoveriesNeeded(winners: Map<String, Set<String>>): Map<TeamProblem, Long> =
        mutex.withLock {
            checkNotNull(awards).recoveriesToRefresh(winners)
        }

    internal suspend fun updateAwards(
        winners: Map<String, Set<String>>,
        request: Map<TeamProblem, Long>,
        accepted: Map<TeamProblem, Balloon>?,
    ) = mutex.withLock {
        val results = checkNotNull(awards)
        val changed = results.setWinners(winners)
        val recovered = accepted?.let { results.applyRecovery(request, it) }.orEmpty()
        reconcile(results, changed + recovered)
    }

    private suspend fun processRun(run: RunInfo) =
        mutex.withLock {
            val id = run.id.value
            val key = TeamProblem(run.teamId.value, run.problemId.value)
            val result = run.result as? RunResult.ICPC
            val candidate =
                if (result != null && result.verdict.isAccepted && !run.isHidden && !result.isAfterFirstOk) {
                    Balloon(id, result.isFirstToSolveRun, key.teamId, key.problemId, run.time)
                } else {
                    null
                }
            if (awards != null) {
                reconcile(awards, awards.updateRun(id, key, candidate, run.isHidden))
            } else {
                val next = candidate?.withDelivery()
                if (next != null && next != state.balloons[id]) publish(BalloonUpdated(next))
                if (next == null && id in state.balloons) publish(BalloonDeleted(id))
            }
        }

    /** Publish a changed award as a single snapshot when it affects several queue entries. */
    private suspend fun reconcile(
        results: AwardResults,
        keys: Set<TeamProblem>,
    ) {
        if (keys.isEmpty()) return
        val previous = state.balloons.filterValues { it.teamProblem in keys }
        val next = mutableMapOf<String, Balloon>()
        for (candidate in results.candidates(keys).values) {
            val pending = results.pending(candidate)
            val balloon = candidate.withDelivery(keepBatch = pending)
            if (!pending || balloon.delivered || balloon.takenBy != null) next[balloon.runId] = balloon
        }
        val removed = previous.keys - next.keys
        val updated = next.filter { (id, balloon) -> previous[id] != balloon }
        when (removed.size + updated.size) {
            0 -> {
                return
            }

            1 -> {
                publish(updated.values.singleOrNull()?.let(::BalloonUpdated) ?: BalloonDeleted(removed.single()))
            }

            else -> {
                publish(state.copy(balloons = state.balloons - removed + updated))
            }
        }
    }

    /** Must be called while holding [mutex]. */
    private suspend fun publish(event: Event) = publish(event.applyTo(state), event)

    private suspend fun publish(
        next: State,
        event: Event? = null,
    ) {
        state = next
        eventFlow.emit(state to event)
    }

    private suspend fun Balloon.withDelivery(keepBatch: Boolean = false): Balloon {
        val delivery = balloonRepository.getDelivery(this)
        val storedBatch = delivery?.get(BALLOON.BATCH_ID)
        val owner = delivery?.get(BALLOON.VOLUNTEER_ID)
        val delivered = delivery?.get(BALLOON.DELIVERED) ?: false
        val batchId =
            when {
                owner == null || delivered || keepBatch -> storedBatch
                isFTS -> null
                seats.isEmpty() -> storedBatch
                else -> activeOrNewBatch(owner)
            }
        if (owner != null && batchId != storedBatch) balloonRepository.setReservedBatch(this, owner, batchId)
        return this.copy(
            takenBy = delivery?.get(VOLUNTEER.LOGIN),
            batchId = batchId,
            delivered = delivered,
        )
    }
}

data class ClientMessage(
    val state: State? = null,
    val event: Event? = null,
) {
    init {
        if (state == null && event == null) {
            throw IllegalArgumentException("Either state or event must be non-null")
        }
        if (state != null && event != null) {
            throw IllegalArgumentException("Only one of state or event must be non-null")
        }
    }
}
