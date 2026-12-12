package org.icpclive.balloons.event

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel.Factory.UNLIMITED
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
import org.icpclive.cds.util.getLogger
import java.util.UUID
import kotlin.getValue

class EventStream(
    private val balloonRepository: BalloonRepository,
    private val cds: Flow<ContestUpdate>,
    seats: List<Seat> = emptyList(),
    val demoReplay: DemoReplay? = null,
    private val inflation: InflationRepository? = null,
    private val palette: InflationPalette = InflationPalette.load(),
) {
    private val seats = demoReplay?.contest?.seats ?: seats.withRows()

    // We maintain current [state] of the contest, and [eventFlow] with updates to that state.
    // When new subscriber arrives, they receive state at the time of connection, and all subsequent updates.
    // To avoid locking by slow clients, we extend buffer capacity of the flow. It may eat RAM.
    //
    // You should never emit manually to [eventFlow] or update [state]. Always use [publish] while holding [mutex],
    // and hold it across the whole read-DB-write sequence so a slower command can't publish a stale snapshot.
    @Volatile
    private var state: State = State(Contest("", listOf(), listOf()), mapOf())
    private val eventFlow = MutableSharedFlow<Pair<State, Event>>(replay = 1, extraBufferCapacity = Int.MAX_VALUE)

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

    suspend fun consumeCds() {
        if (demoReplay != null) {
            restartReplay()
            while (true) {
                advanceReplay()
                delay(250)
            }
        }
        // Restore reports before the first feed update publishes the initial snapshot.
        mutex.withLock { state = state.copy(duplicates = balloonRepository.duplicateReports()) }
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
                if (!hasState || event == Reload) {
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

            val newBalloon = balloon.withDelivery()

            if (balloon != newBalloon) {
                publish(BalloonUpdated(newBalloon))
            }

            true
        }
    }

    enum class ReportResult { CREATED, ALREADY_OPEN, INVALID }

    suspend fun reportDuplicate(
        teamId: String,
        color: String,
        login: String,
    ): ReportResult =
        mutex.withLock {
            val hex = palette.key(color) ?: return ReportResult.INVALID
            if (state.contest.teams.none { it.id == teamId } || state.contest.balloonColors.none { it.hex == hex }) {
                return ReportResult.INVALID
            }
            if (state.duplicates.any { it.teamId == teamId && it.color == hex }) return ReportResult.ALREADY_OPEN
            withContext(NonCancellable) {
                val report = balloonRepository.reportDuplicate(teamId, hex, login)
                publish(DuplicatesUpdated(state.duplicates + report))
                ReportResult.CREATED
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
        hall: String?,
        includeQueue: Boolean,
    ): DeliveryStock? = if (hall == null || hall == INFLATION_HALL) inflation?.deliveryStock(state, palette, includeQueue) else null

    suspend fun batchAvailability(hall: String?): BatchAvailability =
        mutex.withLock { state.batchAvailability(hall, stockFor(hall, includeQueue = false)) }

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
            val balloons = state.selectBatch(count, hall, active, stockFor(hall, includeQueue = true))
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
                    publish(BalloonUpdated(balloon.copy(takenBy = null, batchId = null)))
                }
                true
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
                publish(BalloonUpdated(balloon.copy(takenBy = login, batchId = batchId, delivered = deliver)))
            }
            true
        }

    private suspend fun processContestInfo(contestInfo: ContestInfo) {
        val newContest = Contest(contestInfo).withBalloonColors(palette).copy(seats = seats)

        mutex.withLock {
            if (newContest != state.contest) {
                publish(ContestUpdated(newContest))
            }
        }
    }

    private suspend fun processRun(runInfo: RunInfo) =
        mutex.withLock {
            processRunLocked(runInfo)
        }

    private suspend fun processRunLocked(runInfo: RunInfo) {
        val runId = runInfo.id.value
        val isBalloon = !runInfo.isHidden && runInfo.result.isSolved() && !(runInfo.result as RunResult.ICPC).isAfterFirstOk

        val existingBalloon = state.balloons[runId]

        if (isBalloon) {
            val balloon =
                Balloon(
                    runId = runId,
                    isFTS = (runInfo.result as RunResult.ICPC).isFirstToSolveRun,
                    teamId = runInfo.teamId.value,
                    problemId = runInfo.problemId.value,
                    time = runInfo.time,
                ).withDelivery()

            if (existingBalloon != balloon) {
                // New or updated run, push it.
                if (existingBalloon != null) {
                    logger.info { "Balloon for submission $runId is updated: was ${existingBalloon.isFTS}, now ${balloon.isFTS}" }
                }

                publish(BalloonUpdated(balloon))
            }
        } else if (existingBalloon != null) {
            // Extremely rare: possibly rejudge from OK to WA. We're removing a balloon.
            logger.info { "Balloon for submission $runId is recalled" }
            publish(BalloonDeleted(runId))
        }
    }

    /** Must be called while holding [mutex]. */
    private suspend fun publish(event: Event) {
        state = event.applyTo(state)
        eventFlow.emit(state to event)
    }

    private fun RunResult.isSolved(): Boolean =
        when (this) {
            is RunResult.ICPC -> verdict.isAccepted
            is RunResult.IOI -> false
            is RunResult.InProgress -> false
        }

    private suspend fun Balloon.withDelivery(): Balloon {
        val delivery = balloonRepository.getDelivery(this)
        val storedBatch = delivery?.get(BALLOON.BATCH_ID)
        val owner = delivery?.get(BALLOON.VOLUNTEER_ID)
        val delivered = delivery?.get(BALLOON.DELIVERED) ?: false
        if (delivery != null && (owner != null || delivered)) {
            val pickup =
                when (delivery.get(BALLOON.TRACK_STOCK)) {
                    // A saved batch identifies a regular pickup even if a rejudge has since made this run FTS.
                    null -> if (storedBatch != null) ordinaryPickup(this) else stockAtPickup(this)

                    true -> if (delivery.get(BALLOON.STOCK_COLOR) == null) colorOf(this)?.let { StockAtPickup(true, it) } else null

                    false -> null
                }
            if (pickup != null) balloonRepository.rememberStockAtPickup(this, pickup)
        }
        // The feed determines FTS, including after a rejudge or a restart with older reservations.
        val batchId =
            when {
                owner == null || delivered -> storedBatch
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

    companion object {
        private val logger by getLogger()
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
