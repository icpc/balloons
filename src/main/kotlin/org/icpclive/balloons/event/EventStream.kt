package org.icpclive.balloons.event

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel.Factory.UNLIMITED
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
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
import org.icpclive.balloons.inflation.DeliveryStock
import org.icpclive.balloons.inflation.INFLATION_HALL
import org.icpclive.balloons.inflation.InflationPalette
import org.icpclive.balloons.inflation.InflationRepository
import org.icpclive.balloons.inflation.StockAtPickup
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
    val demoReplay: DemoReplay? = null,
    private val inflation: InflationRepository? = null,
    private val palette: InflationPalette = InflationPalette.load(),
) {
    private val seats = demoReplay?.contest?.seats ?: seats.withRows()
    private val awards = rest?.let { AwardResults() }
    private var feedContest = Contest("", emptyList(), emptyList(), loaded = false)
    private var colors = emptyMap<String, String>()

    // We maintain current [state] of the contest, and [eventFlow] with updates to that state.
    // When new subscriber arrives, they receive state at the time of connection, and all subsequent updates.
    // To avoid locking by slow clients, we extend buffer capacity of the flow. It may eat RAM.
    //
    // You should never emit manually to [eventFlow] or update [state]. Always use [publish] while holding [mutex],
    // and hold it across the whole read-DB-write sequence so a slower command can't publish a stale snapshot.
    @Volatile
    private var state: State = State(feedContest, emptyMap())
    private val eventFlow = MutableSharedFlow<Pair<State, Event?>>(replay = 1, extraBufferCapacity = Int.MAX_VALUE)

    private val mutex = Mutex()

    fun snapshot(): State = state

    // Station changes and carrier reservations must see one another in the same order, including during a replay reset.
    suspend fun <T> withContestState(action: suspend (State) -> T): T = mutex.withLock { action(state) }

    suspend fun restartReplay(expectedGeneration: String? = null): ReplayStatus? =
        mutex.withLock {
            val replay = checkNotNull(demoReplay)
            if (expectedGeneration != null && expectedGeneration != replay.status().generation) return@withLock null
            withContext(NonCancellable) {
                balloonRepository.truncate(keepStationSettings = true)
                replay.restart()
                state = State(replay.contest.withBalloonColors(palette), emptyMap())
                publish(Reload)
                replay.status()
            }
        }

    suspend fun advanceReplay() {
        mutex.withLock {
            checkNotNull(demoReplay).releaseDue { publish(BalloonUpdated(it)) }
        }
    }

    suspend fun replayStatus(): ReplayStatus = mutex.withLock { checkNotNull(demoReplay).status() }

    suspend fun consumeCds() =
        coroutineScope {
            if (demoReplay != null) {
                restartReplay()
                while (true) {
                    advanceReplay()
                    delay(250)
                }
            }
            // Restore reports before either feed can publish the initial snapshot.
            mutex.withLock { state = state.copy(duplicates = balloonRepository.duplicateReports()) }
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
                if (!hasState || event == Reload || event == null) {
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
                    is DeliverBalloon -> balloonRepository.deliverBalloon(balloon, volunteerId, command.onBehalfOf)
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

    suspend fun reportDuplicates(
        teamId: String,
        colors: List<String>,
        login: String,
    ): DuplicateResult? =
        mutex.withLock {
            if (colors.isEmpty() || state.contest.teams.none { it.id == teamId }) return null
            val selected = colors.map { palette.key(it) ?: return null }.distinct()
            if (selected.any { hex -> state.contest.balloonColors.none { it.hex == hex } }) return null
            val open = state.duplicates.filter { it.teamId == teamId }.map { it.color }.toSet()
            val fresh = selected.filterNot { it in open }
            if (fresh.isEmpty()) return DuplicateResult(0, selected.size)
            withContext(NonCancellable) {
                val reports = balloonRepository.reportDuplicates(teamId, fresh, login)
                publish(DuplicatesUpdated(state.duplicates + reports))
                DuplicateResult(reports.size, selected.size - fresh.size)
            }
        }

    suspend fun resolveDuplicate(id: Long): Boolean =
        mutex.withLock {
            withContext(NonCancellable) {
                if (!balloonRepository.resolveDuplicate(id)) return@withContext false
                publish(DuplicatesUpdated(state.duplicates.filterNot { it.id == id }))
                true
            }
        }

    private suspend fun reserveBalloon(
        balloon: Balloon,
        volunteerId: Long,
    ): Boolean {
        if (balloon.isFTS || seats.isEmpty() || balloon.takenBy != null || balloon.delivered) {
            return balloonRepository.reserveBalloon(balloon, volunteerId, stockAtPickup(balloon))
        }
        return balloonRepository.changeBatch(listOf(balloon), volunteerId, activeOrNewBatch(volunteerId), deliver = false, ::stockAtPickup)
    }

    private fun stockAtPickup(balloon: Balloon): StockAtPickup? = if (balloon.isFTS) StockAtPickup(false) else ordinaryPickup(balloon)

    private fun ordinaryPickup(balloon: Balloon): StockAtPickup? {
        val team = state.contest.teams.find { it.id == balloon.teamId } ?: return null
        if (team.hall != INFLATION_HALL) return StockAtPickup(false)
        return StockAtPickup(true, colorOf(balloon))
    }

    private fun colorOf(balloon: Balloon): String? = palette.key(state.contest.problems.find { it.id == balloon.problemId }?.color)

    private suspend fun activeOrNewBatch(volunteerId: Long): String =
        balloonRepository.activeBatchId(volunteerId) ?: UUID.randomUUID().toString()

    private suspend fun stockFor(
        hall: String,
        includeQueue: Boolean,
    ): DeliveryStock? = if (hall == INFLATION_HALL) inflation?.deliveryStock(state, palette, includeQueue) else null

    suspend fun batchAvailability(hall: String): BatchAvailability =
        mutex.withLock { state.batchAvailability(hall, stockFor(hall, includeQueue = false)) }

    // The same number of stops may hide a replacement, even a new pickup of the very same run.
    private fun List<Balloon>.matches(expected: Map<String, String?>?): Boolean =
        expected == null || associate { it.runId to it.pickupId } == expected

    suspend fun takeBatch(
        count: Int,
        hall: String?,
        volunteerId: Long,
        login: String,
        batchId: String? = null,
        expectedSize: Int = 0,
        expectedItems: Map<String, String?>? = null,
    ): Boolean =
        mutex.withLock {
            if (hall == null || !hall.isSpecificHall()) return false
            val active = state.balloons.values.filter { it.batchId != null && it.takenBy == login && !it.delivered }
            if (count <= 0 || active.size != expectedSize || active.firstOrNull()?.batchId != batchId) return false
            if (!active.matches(expectedItems)) return false
            val balloons = state.selectBatch(count, hall, active, stockFor(hall, includeQueue = true))
            changeBatch(balloons, volunteerId, login, batchId ?: activeOrNewBatch(volunteerId), deliver = false)
        }

    suspend fun reportLoss(
        runId: String,
        pickupId: String,
        volunteerId: Long,
    ): Boolean =
        mutex.withLock {
            val balloon = state.balloons[runId] ?: return false
            if (inflation == null || balloon.pickupId != pickupId || balloon.delivered || balloon.isFTS) return false
            withContext(NonCancellable) {
                if (!inflation.loseInTransit(balloon, volunteerId, UUID.fromString(pickupId))) return@withContext false
                publishDelivery(balloon.copy(takenBy = null, batchId = null, pickupId = null))
                true
            }
        }

    suspend fun deliverBatch(
        batchId: String,
        volunteerId: Long,
        login: String,
        stop: DeliveryStop? = null,
        expectedItems: Map<String, String?>? = stop?.expectedItems,
    ): Boolean =
        mutex.withLock {
            val teams = state.contest.teams.associateBy { it.id }
            val balloons =
                state.balloons.values.filter { balloon ->
                    val team = teams[balloon.teamId]
                    val atStop = stop == null || (stop.place == (team?.displayName ?: balloon.teamId) && stop.hall == team?.hall)
                    atStop && balloon.batchId == batchId && balloon.takenBy == login && !balloon.delivered
                }
            if (!balloons.matches(expectedItems)) return false
            changeBatch(balloons, volunteerId, login, batchId, deliver = true)
        }

    suspend fun returnBatch(
        batchId: String,
        volunteerId: Long,
        login: String,
        expectedItems: Map<String, String?>? = null,
    ): Boolean =
        mutex.withLock {
            withContext(NonCancellable) {
                val balloons = state.balloons.values.filter { it.batchId == batchId && it.takenBy == login && !it.delivered }
                if (!balloons.matches(expectedItems)) return@withContext false
                if (balloons.isEmpty() || !balloonRepository.returnBatch(balloons, batchId, volunteerId)) return@withContext false
                for (balloon in balloons) {
                    publishDelivery(balloon.copy(takenBy = null, batchId = null, pickupId = null))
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
            if (balloons.isEmpty() ||
                !balloonRepository.changeBatch(balloons, volunteerId, batchId, deliver, ::stockAtPickup)
            ) {
                return@withContext false
            }
            for (balloon in balloons) {
                val pickupId =
                    if (!deliver && inflation != null && stockAtPickup(balloon)?.color != null) UUID.randomUUID().toString() else null
                publish(BalloonUpdated(balloon.copy(takenBy = login, batchId = batchId, delivered = deliver, pickupId = pickupId)))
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
        val contest = if (problems == feedContest.problems) feedContest else feedContest.copy(problems = problems)
        val next = if (contest.loaded) contest.withBalloonColors(palette) else contest
        if (next != state.contest) {
            if (inflation != null) next.problems.forEach { palette.problemKey(it) }
            publish(ContestUpdated(next))
        }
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
        // Persist the transition under the same mutex even if all station tabs are closed.
        if (!state.hasStarted && next.hasStarted) inflation?.contestStarted()
        state = next
        eventFlow.emit(state to event)
    }

    private suspend fun Balloon.withDelivery(keepBatch: Boolean = false): Balloon {
        val delivery = balloonRepository.getDelivery(this)
        val storedBatch = delivery?.get(BALLOON.BATCH_ID)
        val owner = delivery?.get(BALLOON.VOLUNTEER_ID)
        val delivered = delivery?.get(BALLOON.DELIVERED) ?: false
        var trackedColor = delivery?.get(BALLOON.STOCK_COLOR)
        if (delivery != null && (owner != null || delivered)) {
            val pickup =
                when (delivery.get(BALLOON.TRACK_STOCK)) {
                    // A saved batch identifies a regular pickup even if a rejudge has since made this run FTS.
                    null -> if (storedBatch != null) ordinaryPickup(this) else stockAtPickup(this)

                    true -> if (delivery.get(BALLOON.STOCK_COLOR) == null) colorOf(this)?.let { StockAtPickup(true, it) } else null

                    false -> null
                }
            if (pickup != null) {
                balloonRepository.rememberStockAtPickup(this, pickup)
                trackedColor = trackedColor ?: pickup.color
            }
        }
        // The reconciled contest determines FTS, including after a rejudge or a restart with older reservations.
        val batchId =
            when {
                owner == null || delivered || keepBatch -> storedBatch
                isFTS -> null
                seats.isEmpty() -> storedBatch
                else -> activeOrNewBatch(owner)
            }
        if (owner != null && batchId != storedBatch) balloonRepository.setReservedBatch(this, owner, batchId)
        val login = delivery?.get(VOLUNTEER.LOGIN)
        val pickupId =
            if (inflation != null && !delivered && !isFTS && login != null && trackedColor != null) {
                state.balloons[runId]?.takeIf { it.takenBy == login }?.pickupId ?: UUID.randomUUID().toString()
            } else {
                null
            }
        return this.copy(
            takenBy = login,
            pickupId = pickupId,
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
