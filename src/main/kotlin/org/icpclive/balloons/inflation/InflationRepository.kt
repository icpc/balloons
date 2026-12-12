package org.icpclive.balloons.inflation

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.icpclive.balloons.db.DatabaseConfig
import org.icpclive.balloons.db.tables.records.InflationBatchRecord
import org.icpclive.balloons.db.tables.records.InflationPlanRecord
import org.icpclive.balloons.db.tables.records.InflationStationRecord
import org.icpclive.balloons.db.tables.references.BALLOON
import org.icpclive.balloons.event.Balloon
import org.icpclive.balloons.event.State
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import java.sql.DriverManager
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import org.icpclive.balloons.db.tables.references.INFLATION_BATCH as B
import org.icpclive.balloons.db.tables.references.INFLATION_DEFERRAL as D
import org.icpclive.balloons.db.tables.references.INFLATION_GUARD as G
import org.icpclive.balloons.db.tables.references.INFLATION_LOSS as L
import org.icpclive.balloons.db.tables.references.INFLATION_PLAN as P
import org.icpclive.balloons.db.tables.references.INFLATION_STATION as S
import org.icpclive.balloons.db.tables.references.INFLATION_STOCK as K
import org.icpclive.balloons.db.tables.references.INFLATION_TARGET as T

@Serializable
data class InflationCommand(
    val type: String,
    val batchId: String? = null,
    val quantity: Int? = null,
    val color: String? = null,
    val expected: Int? = null,
    val batchSize: Int? = null,
    val skipLength: Int? = null,
    val operationId: String? = null,
    val targets: Map<String, Int>? = null,
    val revision: Long? = null,
)

class StationConflict : RuntimeException()

class InflationRepository(
    private val config: DatabaseConfig,
) {
    private suspend fun <T> withStations(action: (DSLContext) -> T): T =
        withContext(Dispatchers.IO) {
            DriverManager.getConnection(config.toJdbcUrl()).use { connection ->
                DSL.using(connection, SQLDialect.H2).transactionResult { tx ->
                    val db = tx.dsl()
                    // Lock before reading ANY reservations, including when two stations are both new.
                    db.selectFrom(G).where(G.ID.eq(1)).forUpdate().fetchSingle()
                    action(db)
                }
            }
        }

    internal suspend fun contestStarted() = withStations { db -> markStarted(db.fetchSingle(P)) }

    // The feed status is informational. Operators control the plan independently.
    private fun markStarted(plan: InflationPlanRecord) {
        if (plan.contestStarted == true) return
        plan.contestStarted = true
        plan.update()
    }

    suspend fun apply(
        stationId: String,
        command: InflationCommand,
        palette: InflationPalette,
        contest: () -> State,
    ): InflationView =
        withStations { db ->
            val state = contest()
            val plan = db.fetchSingle(P)
            if (state.hasStarted) markStarted(plan)
            val station =
                db.fetchOne(S, S.ID.eq(stationId)) ?: run {
                    db.insertInto(S).set(S.ID, stationId).execute()
                    db.fetchSingle(S, S.ID.eq(stationId))
                }
            StationSession(db, station, palette, InflationDemand(state, palette), plan).apply(command)
        }

    // The physical balloon is gone. Reopen the request and charge the original color atomically.
    internal suspend fun loseInTransit(
        balloon: Balloon,
        volunteerId: Long,
        operationId: UUID,
    ): Boolean =
        withStations { db ->
            val held =
                BALLOON.VOLUNTEER_ID.eq(volunteerId)
                    .and(BALLOON.TEAM_ID.eq(balloon.teamId)).and(BALLOON.PROBLEM_ID.eq(balloon.problemId))
                    .and(BALLOON.DELIVERED.eq(false)).and(BALLOON.TRACK_STOCK.eq(true))
            val color = db.select(BALLOON.STOCK_COLOR).from(BALLOON).where(held).forUpdate().fetchOne()?.value1()
            if (color == null || db.fetchExists(L, L.OPERATION_ID.eq(operationId))) return@withStations false
            val supply = InflationInventory(db)
            if ((supply.stock[color] ?: 0) + (supply.netProduced[color] ?: 0L) <= 0) return@withStations false
            db.insertInto(L).set(L.OPERATION_ID, operationId).set(L.COLOR, color).set(L.QUANTITY, 1)
                .set(L.VOLUNTEER_ID, volunteerId).set(L.TEAM_ID, balloon.teamId).set(L.PROBLEM_ID, balloon.problemId).execute()
            val updated =
                db.update(BALLOON).setNull(BALLOON.VOLUNTEER_ID).setNull(BALLOON.BATCH_ID)
                    .setNull(BALLOON.TRACK_STOCK).setNull(BALLOON.STOCK_COLOR).where(held).execute()
            check(updated == 1)
            true
        }

    suspend fun deliveryStock(
        state: State,
        palette: InflationPalette,
        includeQueue: Boolean = true,
    ): DeliveryStock =
        withStations { db ->
            val demand = InflationDemand(state, palette)
            val supply = InflationSupply(db, demand)
            val ranks = if (includeQueue) supply.queueRanks() else emptyMap()
            DeliveryStock(supply.free, ranks, demand.problemColors)
        }
}

private fun DSLContext.issuedBalloons(demand: InflationDemand): Map<Pair<String, String>, String?> =
    select(BALLOON.TEAM_ID, BALLOON.PROBLEM_ID, BALLOON.TRACK_STOCK, BALLOON.STOCK_COLOR, BALLOON.BATCH_ID).from(BALLOON)
        .where(BALLOON.VOLUNTEER_ID.isNotNull.or(BALLOON.DELIVERED.eq(true)))
        .fetchMap({ row -> row[BALLOON.TEAM_ID]!! to row[BALLOON.PROBLEM_ID]!! }) { row ->
            val problem = row[BALLOON.PROBLEM_ID]!!
            when (row[BALLOON.TRACK_STOCK]) {
                true -> row[BALLOON.STOCK_COLOR] ?: demand.problemColors[problem]
                false -> null
                null -> demand.legacyColor(row[BALLOON.TEAM_ID]!!, problem, row[BALLOON.BATCH_ID] != null)
            }
        }

private fun Map<Pair<String, String>, String?>.countsByColor() = values.filterNotNull().groupingBy { it }.eachCount()

private class InflationInventory(
    db: DSLContext,
) {
    val stock = db.select(K.COLOR, K.QUANTITY).from(K).fetch().associate { it.value1()!! to it.value2()!! }
    private val produced =
        db.select(B.COLOR, DSL.sum(B.CONFIRMED)).from(B).where(B.STATUS.eq("done")).groupBy(B.COLOR)
            .fetch().associate { it.value1()!! to it.value2()!!.toLong() }
    val lost =
        db.select(L.COLOR, DSL.sum(L.QUANTITY)).from(L).groupBy(L.COLOR)
            .fetch().associate { it.value1()!! to it.value2()!!.toLong() }
    val netProduced = (produced.keys + lost.keys).associateWith { (produced[it] ?: 0L) - (lost[it] ?: 0L) }
}

private class InflationSupply(
    private val db: DSLContext,
    private val demand: InflationDemand,
) {
    private val inventory = InflationInventory(db)
    private val issued = db.issuedBalloons(demand)
    val free = demand.free(inventory.stock, inventory.netProduced, issued.countsByColor())
    val lost get() = inventory.lost
    val unassigned: Int get() = demand.unassigned(issued.keys)

    fun queue(
        active: List<InflationBatch>,
        deferrals: Map<String, ColorDeferral>,
        previous: String?,
        targets: Map<String, PreparationTarget> = emptyMap(),
    ): List<ColorQueue> = demand.queue(inventory.stock, inventory.netProduced, free, issued.keys, active, deferrals, previous, targets)

    fun queueRanks(): Map<String, Int> {
        val active = db.activeBatches()
        val ranks = active.associate { it.color to 0 }.toMutableMap()
        for (station in db.selectFrom(S).where(S.PAUSED.eq(false)).fetch()) {
            val queue = queue(active, db.deferrals(station), station.lastColor)
            queue.asSequence().filter { it.remaining > 0 && it.deferredFor == 0L }.forEachIndexed { index, row ->
                ranks.merge(row.color, index + 1, ::minOf)
            }
        }
        return ranks
    }
}

private fun DSLContext.activeBatches(): List<InflationBatch> =
    select(B.ID, S.NUMBER, B.COLOR, B.PLANNED, B.PREPARATION).from(B).join(S).on(S.ID.eq(B.STATION_ID))
        .where(B.STATUS.eq("active")).orderBy(S.NUMBER).fetch {
            InflationBatch(it.value1()!!, it.value2()!!, it.value3()!!, it.value4()!!, 0, it.value5()!!)
        }

private fun DSLContext.deferrals(station: InflationStationRecord): Map<String, ColorDeferral> =
    selectFrom(D).where(D.STATION_ID.eq(station.id).and(D.RESUME_AFTER.gt(station.completed)))
        .fetch().associate { it.color to ColorDeferral(it.resumeAfter - station.completed!!, it.preparation == true) }

private class StationSession(
    private val db: DSLContext,
    private val station: InflationStationRecord,
    private val palette: InflationPalette,
    private val demand: InflationDemand,
    private val plan: InflationPlanRecord,
) {
    private val number = checkNotNull(station.number)
    private val now = OffsetDateTime.now(ZoneOffset.UTC)

    private var targets = db.selectFrom(T).fetch().associate { it.color to PreparationTarget(it.quantity, it.issuedBefore!!) }
    private val preparing get() = targets.isNotEmpty()

    private fun replaceTargets(next: Map<String, PreparationTarget>) {
        db.deleteFrom(T).execute()
        for ((key, target) in next) {
            db.insertInto(T, T.COLOR, T.QUANTITY, T.ISSUED_BEFORE).values(key, target.quantity, target.issuedBefore).execute()
        }
        // Preserve deliberate skips of live orders when the operator ends preparation.
        db.deleteFrom(D).where(D.PREPARATION.eq(true).and(D.COLOR.notIn(next.keys))).execute()
        targets = next
        plan.revision = plan.revision!! + 1
    }

    private fun prepare(command: InflationCommand) {
        if (command.revision != plan.revision) throw StationConflict()
        val next = mutableMapOf<String, Int>()
        for ((value, count) in requireNotNull(command.targets)) {
            val key = requireNotNull(palette.key(value))
            require(key in palette.colors || key in demand.problemColors.values || key in targets)
            require(count >= 0 && next.put(key, count) == null)
        }
        val positive = next.filterValues { it > 0 }
        require(positive.isNotEmpty())
        if (!preparing) station.paused = false
        val issued = db.issuedBalloons(demand).countsByColor()
        replaceTargets(
            positive.mapValues { (key, quantity) ->
                // Edits must not start refilling the balloons already handed to runners.
                PreparationTarget(quantity, targets[key]?.issuedBefore ?: issued[key] ?: 0)
            },
        )
    }

    private fun activeBatch(id: String?): InflationBatchRecord {
        val batch = id?.let { db.fetchOne(B, B.ID.eq(it).and(B.STATION_ID.eq(station.id)).and(B.STATUS.eq("active"))) }
        return batch ?: throw StationConflict()
    }

    private fun start(
        color: String,
        count: Int,
        preparation: Boolean,
    ): InflationBatch {
        val id = UUID.randomUUID().toString()
        db.insertInto(B)
            .set(B.ID, id).set(B.STATION_ID, station.id)
            .set(B.COLOR, color).set(B.PLANNED, count).set(B.PREPARATION, preparation)
            .set(B.STARTED_AT, now).set(B.STATUS, "active").execute()
        station.lastColor = color
        return InflationBatch(id, number, color, count, 0, preparation)
    }

    private fun finish(command: InflationCommand) {
        val batch = activeBatch(command.batchId)
        if (command.type == "skip") {
            if (batch.preparation != true || batch.color in targets) {
                val after = station.completed!! + station.skipLength!!
                db.insertInto(D, D.STATION_ID, D.COLOR, D.RESUME_AFTER, D.PREPARATION)
                    .values(station.id, batch.color, after, batch.preparation)
                    .onDuplicateKeyUpdate().set(D.RESUME_AFTER, after).set(D.PREPARATION, batch.preparation).execute()
            }
            batch.status = "skipped"
            station.undoId = null
        } else {
            val count = command.quantity ?: batch.planned
            require(count in 1..batch.planned)
            batch.confirmed = count
            batch.status = "done"
            station.completed = station.completed!! + 1
            station.undoId = batch.id
        }
        batch.endedAt = now
        batch.update()
    }

    private fun undo(id: String?) {
        if (id == null || id != station.undoId) throw StationConflict()
        val done = db.fetchSingle(B, B.ID.eq(id).and(B.STATION_ID.eq(station.id)).and(B.STATUS.eq("done")))
        if ((InflationSupply(db, demand).free[done.color] ?: 0L) < done.confirmed!!) throw StationConflict()
        // Never displace a live order or recreate a preparation task after the switch.
        if (done.preparation != true) {
            db.update(B).set(B.STATUS, "released").set(B.ENDED_AT, now)
                .where(B.STATION_ID.eq(station.id).and(B.STATUS.eq("active"))).execute()
            start(done.color, done.confirmed!!, preparation = false)
        }
        done.status = "undone"
        done.update()
        station.completed = station.completed!! - 1
        station.undoId = null
    }

    private fun color(command: InflationCommand): String = requireNotNull(palette.key(command.color))

    private fun setStock(command: InflationCommand) {
        val key = color(command)
        val quantity = requireNotNull(command.quantity)
        require(quantity >= 0 && command.expected != null)
        val previous = db.fetchOne(K, K.COLOR.eq(key))?.quantity ?: 0
        if (previous != command.expected && previous != quantity) throw StationConflict()
        if (quantity < previous && previous - quantity > (InflationSupply(db, demand).free[key] ?: 0L)) throw StationConflict()
        db.insertInto(K, K.COLOR, K.QUANTITY).values(key, quantity).onDuplicateKeyUpdate().set(K.QUANTITY, quantity).execute()
    }

    private fun loseReady(command: InflationCommand) {
        val key = color(command)
        val quantity = requireNotNull(command.quantity)
        val operationId = UUID.fromString(requireNotNull(command.operationId))
        require(quantity > 0 && command.expected != null)
        val supply = InflationSupply(db, demand)
        if (db.fetchExists(L, L.OPERATION_ID.eq(operationId)) ||
            (supply.lost[key] ?: 0L) != command.expected.toLong() ||
            (supply.free[key] ?: 0L) < quantity
        ) {
            throw StationConflict()
        }
        db.insertInto(L).set(L.OPERATION_ID, operationId).set(L.COLOR, key)
            .set(L.QUANTITY, quantity).set(L.STATION_ID, station.id).execute()
    }

    fun apply(command: InflationCommand): InflationView {
        when (command.type) {
            "prepare" -> {
                prepare(command)
            }

            "endPreparation" -> {
                if (!preparing || command.revision != plan.revision) throw StationConflict()
                replaceTargets(emptyMap())
            }

            "sync" -> { /* An idle, running station may receive its next batch below. */ }

            "pause" -> {
                station.paused = true
            }

            "resume" -> {
                station.paused = false
            }

            "finish", "skip" -> {
                finish(command)
            }

            "undo" -> {
                undo(command.batchId)
            }

            "restore" -> {
                db.deleteFrom(D).where(D.STATION_ID.eq(station.id).and(D.COLOR.eq(color(command)))).execute()
            }

            "loss" -> {
                loseReady(command)
            }

            "stock" -> {
                setStock(command)
            }

            "settings" -> {
                station.batchSize = requireNotNull(command.batchSize).also { require(it > 0) }
                station.skipLength = requireNotNull(command.skipLength).also { require(it > 0) }
            }

            else -> {
                throw IllegalArgumentException("Unknown station operation")
            }
        }

        val supply = InflationSupply(db, demand)
        val active = db.activeBatches().toMutableList()
        val deferrals = db.deferrals(station)

        fun queue() = supply.queue(active, deferrals, station.lastColor, targets)
        var colors = queue()
        if (station.paused == false && active.none { it.station == number }) {
            val next = colors.firstOrNull { it.remaining > 0 && it.deferredFor == 0L }
            if (next != null) {
                // Never pad a live batch with speculative work, even for the same color.
                val preparation = next.liveRemaining == 0
                val count = minOf(station.batchSize!!, if (preparation) next.remaining else next.liveRemaining)
                active.add(start(next.color, count, preparation))
                colors = queue()
            }
        }
        if (station.touched()) station.update()
        if (plan.touched()) plan.update()
        val undo =
            station.undoId?.let {
                db.fetchOne(B, B.ID.eq(it))
            }?.let { InflationBatch(it.id, number, it.color, it.planned, it.confirmed!!, it.preparation!!) }
        val free = supply.free
        val rows =
            colors.map {
                val available = free[it.color] ?: 0L
                it.copy(
                    free = available,
                    lost = supply.lost[it.color] ?: 0L,
                    planReady = if (it.target > 0) it.planReady else available.coerceAtLeast(0),
                )
            }
        return InflationView(
            number,
            station.paused!!,
            station.batchSize!!,
            station.skipLength!!,
            rows,
            supply.unassigned,
            active,
            undo,
            preparing,
            plan.revision!!,
            plan.contestStarted!!,
            demand.loaded,
        )
    }
}
