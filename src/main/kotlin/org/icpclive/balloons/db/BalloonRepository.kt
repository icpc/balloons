package org.icpclive.balloons.db

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.await
import kotlinx.coroutines.reactive.awaitFirstOrNull
import kotlinx.coroutines.reactive.awaitSingle
import kotlinx.coroutines.withContext
import org.icpclive.balloons.db.tables.records.DuplicateReportRecord
import org.icpclive.balloons.db.tables.references.BALLOON
import org.icpclive.balloons.db.tables.references.DUPLICATE_REPORT
import org.icpclive.balloons.db.tables.references.INFLATION_BATCH
import org.icpclive.balloons.db.tables.references.INFLATION_DEFERRAL
import org.icpclive.balloons.db.tables.references.INFLATION_GUARD
import org.icpclive.balloons.db.tables.references.INFLATION_LOSS
import org.icpclive.balloons.db.tables.references.INFLATION_OBSERVATION
import org.icpclive.balloons.db.tables.references.INFLATION_PLAN
import org.icpclive.balloons.db.tables.references.INFLATION_STATION
import org.icpclive.balloons.db.tables.references.INFLATION_STOCK
import org.icpclive.balloons.db.tables.references.INFLATION_TARGET
import org.icpclive.balloons.db.tables.references.VOLUNTEER
import org.icpclive.balloons.event.Balloon
import org.icpclive.balloons.event.DuplicateReport
import org.icpclive.balloons.inflation.StockAtPickup
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.exception.IntegrityConstraintViolationException
import org.jooq.impl.DSL
import org.jooq.impl.DSL.row
import java.sql.DriverManager

class BalloonRepository(
    private val jooq: DSLContext,
    private val config: DatabaseConfig,
) {
    private fun DuplicateReportRecord.toReport() = DuplicateReport(id!!, teamId, color, reportedBy)

    suspend fun duplicateReports(): List<DuplicateReport> =
        jooq.selectFrom(DUPLICATE_REPORT)
            .orderBy(DUPLICATE_REPORT.ID)
            .fetchAsync().await().map { it.toReport() }

    suspend fun reportDuplicates(
        teamId: String,
        colors: List<String>,
        login: String,
    ): List<DuplicateReport> =
        jooq.insertInto(DUPLICATE_REPORT, DUPLICATE_REPORT.TEAM_ID, DUPLICATE_REPORT.COLOR, DUPLICATE_REPORT.REPORTED_BY)
            .valuesOfRows(colors.map { row(teamId, it, login) })
            .returning().fetchAsync().await().map { it.toReport() }

    suspend fun resolveDuplicate(id: Long): Boolean =
        jooq.deleteFrom(DUPLICATE_REPORT)
            .where(DUPLICATE_REPORT.ID.eq(id))
            .awaitSingle() > 0

    /**
     * @return record containing delivery status (`BALLOON.DELIVERED`) and responsible volunteer login (`VOLUNTEER.LOGIN`)
     */
    suspend fun getDelivery(balloon: Balloon): Record? =
        jooq.select(BALLOON.DELIVERED, BALLOON.BATCH_ID, BALLOON.VOLUNTEER_ID, VOLUNTEER.LOGIN, BALLOON.TRACK_STOCK, BALLOON.STOCK_COLOR)
            .from(BALLOON)
            .leftJoin(VOLUNTEER).on(BALLOON.VOLUNTEER_ID.eq(VOLUNTEER.ID))
            .where(
                BALLOON.PROBLEM_ID.eq(balloon.problemId),
                BALLOON.TEAM_ID.eq(balloon.teamId),
            )
            .awaitFirstOrNull()

    /**
     * @return `true` if balloon is reserved for this volunteer (even if it already was), `false` otherwise
     */
    suspend fun reserveBalloon(
        balloon: Balloon,
        volunteerId: Long,
        pickup: StockAtPickup? = null,
    ): Boolean =
        try {
            jooq.mergeInto(BALLOON)
                .using(jooq.selectOne())
                .on(
                    BALLOON.PROBLEM_ID.eq(balloon.problemId),
                    BALLOON.TEAM_ID.eq(balloon.teamId),
                )
                .whenMatchedAnd(BALLOON.VOLUNTEER_ID.isNull.and(BALLOON.DELIVERED.eq(false)))
                .thenUpdate().set(BALLOON.VOLUNTEER_ID, volunteerId)
                .set(BALLOON.TRACK_STOCK, pickup?.tracked)
                .set(BALLOON.STOCK_COLOR, pickup?.color)
                .whenMatchedAnd(BALLOON.VOLUNTEER_ID.eq(volunteerId).or(BALLOON.VOLUNTEER_ID.isNull))
                .thenUpdate().set(BALLOON.VOLUNTEER_ID, volunteerId)
                .whenNotMatchedThenInsert()
                .set(BALLOON.PROBLEM_ID, balloon.problemId)
                .set(BALLOON.TEAM_ID, balloon.teamId)
                .set(BALLOON.VOLUNTEER_ID, volunteerId)
                .set(BALLOON.TRACK_STOCK, pickup?.tracked)
                .set(BALLOON.STOCK_COLOR, pickup?.color)
                .awaitSingle() > 0
        } catch (_: IntegrityConstraintViolationException) {
            false
        }

    suspend fun rememberStockAtPickup(
        balloon: Balloon,
        pickup: StockAtPickup,
    ) {
        jooq.update(BALLOON)
            .set(BALLOON.TRACK_STOCK, pickup.tracked)
            .set(BALLOON.STOCK_COLOR, DSL.coalesce(BALLOON.STOCK_COLOR, pickup.color))
            .where(
                BALLOON.PROBLEM_ID.eq(balloon.problemId),
                BALLOON.TEAM_ID.eq(balloon.teamId),
                BALLOON.VOLUNTEER_ID.isNotNull.or(BALLOON.DELIVERED.eq(true)),
                BALLOON.TRACK_STOCK.isNull.or(BALLOON.TRACK_STOCK.eq(pickup.tracked).and(BALLOON.STOCK_COLOR.isNull)),
            )
            .awaitSingle()
    }

    /**
     * @return `true` if balloon was dropped, `false` otherwise
     */
    suspend fun dropBalloon(
        balloon: Balloon,
        volunteerId: Long,
    ): Boolean =
        jooq.update(BALLOON)
            .setNull(BALLOON.VOLUNTEER_ID)
            .setNull(BALLOON.BATCH_ID)
            .setNull(BALLOON.TRACK_STOCK)
            .setNull(BALLOON.STOCK_COLOR)
            .where(
                BALLOON.PROBLEM_ID.eq(balloon.problemId),
                BALLOON.TEAM_ID.eq(balloon.teamId),
                BALLOON.VOLUNTEER_ID.eq(volunteerId),
                BALLOON.DELIVERED.eq(false),
            )
            .awaitSingle() > 0

    /**
     * Check the manager's current permissions and the carrier seen on screen in the same update.
     * @return `true` if balloon is delivered (even if it already was), `false` otherwise
     */
    suspend fun deliverBalloon(
        balloon: Balloon,
        volunteerId: Long,
        onBehalfOf: String? = null,
    ): Boolean {
        val allowed =
            if (onBehalfOf == null) {
                BALLOON.VOLUNTEER_ID.eq(volunteerId)
            } else {
                val carrierId = jooq.select(VOLUNTEER.ID).from(VOLUNTEER).where(VOLUNTEER.LOGIN.eq(onBehalfOf))
                val manager =
                    jooq.selectOne().from(VOLUNTEER)
                        .where(VOLUNTEER.ID.eq(volunteerId), VOLUNTEER.CAN_ACCESS.eq(true), VOLUNTEER.CAN_MANAGE.eq(true))
                BALLOON.VOLUNTEER_ID.eq(carrierId).andExists(manager)
            }
        return jooq.update(BALLOON)
            .set(BALLOON.DELIVERED, true)
            .where(
                BALLOON.PROBLEM_ID.eq(balloon.problemId),
                BALLOON.TEAM_ID.eq(balloon.teamId),
                allowed,
            )
            .awaitSingle() > 0
    }

    suspend fun setReservedBatch(
        balloon: Balloon,
        volunteerId: Long,
        batchId: String?,
    ) {
        jooq.update(BALLOON)
            .set(BALLOON.BATCH_ID, batchId)
            .where(
                BALLOON.PROBLEM_ID.eq(balloon.problemId),
                BALLOON.TEAM_ID.eq(balloon.teamId),
                BALLOON.VOLUNTEER_ID.eq(volunteerId),
                BALLOON.DELIVERED.eq(false),
            )
            .awaitSingle()
    }

    suspend fun activeBatchId(volunteerId: Long): String? =
        jooq.select(BALLOON.BATCH_ID)
            .from(BALLOON)
            .where(BALLOON.VOLUNTEER_ID.eq(volunteerId), BALLOON.DELIVERED.eq(false), BALLOON.BATCH_ID.isNotNull)
            .orderBy(BALLOON.BATCH_ID)
            .limit(1)
            .awaitFirstOrNull()?.value1()

    suspend fun returnBatch(
        balloons: List<Balloon>,
        batchId: String,
        volunteerId: Long,
    ): Boolean =
        jooq.update(BALLOON)
            .setNull(BALLOON.VOLUNTEER_ID)
            .setNull(BALLOON.BATCH_ID)
            .setNull(BALLOON.TRACK_STOCK)
            .setNull(BALLOON.STOCK_COLOR)
            .where(
                row(BALLOON.TEAM_ID, BALLOON.PROBLEM_ID).`in`(balloons.map { row(it.teamId, it.problemId) }),
                BALLOON.BATCH_ID.eq(batchId),
                BALLOON.VOLUNTEER_ID.eq(volunteerId),
                BALLOON.DELIVERED.eq(false),
            )
            .awaitSingle() > 0

    suspend fun changeBatch(
        balloons: List<Balloon>,
        volunteerId: Long,
        batchId: String,
        deliver: Boolean,
        stockAtPickup: (Balloon) -> StockAtPickup? = { null },
    ): Boolean =
        withContext(Dispatchers.IO) {
            // The regular repository connection is shared with other requests.
            DriverManager.getConnection(config.toJdbcUrl()).use { connection ->
                connection.autoCommit = false
                val sql =
                    if (deliver) {
                        """update balloon set delivered = true
                   where team_id = ? and problem_id = ? and volunteer_id = ? and batch_id = ? and delivered = false"""
                    } else {
                        """merge into balloon b using (values (cast(? as varchar), cast(? as varchar), cast(? as bigint),
                           cast(? as varchar), cast(? as boolean), cast(? as varchar)))
                   s(team, problem, owner_id, batch, track_stock, stock_color)
                   on b.team_id = s.team and b.problem_id = s.problem
                   when matched and b.volunteer_id is null and b.delivered = false
                       then update set volunteer_id = s.owner_id, batch_id = s.batch,
                           track_stock = s.track_stock, stock_color = s.stock_color
                   when not matched then insert (team_id, problem_id, volunteer_id, batch_id, track_stock, stock_color)
                       values (s.team, s.problem, s.owner_id, s.batch, s.track_stock, s.stock_color)"""
                    }
                connection.prepareStatement(sql).use { statement ->
                    val success =
                        balloons.all {
                            statement.setString(1, it.teamId)
                            statement.setString(2, it.problemId)
                            statement.setLong(3, volunteerId)
                            statement.setString(4, batchId)
                            if (!deliver) {
                                val pickup = stockAtPickup(it)
                                statement.setObject(5, pickup?.tracked)
                                statement.setString(6, pickup?.color)
                            }
                            statement.executeUpdate() == 1
                        }
                    if (success) connection.commit() else connection.rollback()
                    success
                }
            }
        }

    suspend fun truncate(keepStationSettings: Boolean = false) {
        withContext(Dispatchers.IO) {
            DriverManager.getConnection(config.toJdbcUrl()).use { connection ->
                DSL.using(connection).transaction { tx ->
                    val db = tx.dsl()
                    db.selectFrom(INFLATION_GUARD).where(INFLATION_GUARD.ID.eq(1)).forUpdate().fetchSingle()
                    db.deleteFrom(INFLATION_TARGET).execute()
                    db.update(INFLATION_PLAN).set(INFLATION_PLAN.CONTEST_STARTED, false)
                        .set(INFLATION_PLAN.REVISION, INFLATION_PLAN.REVISION.plus(1L)).execute()
                    db.deleteFrom(INFLATION_LOSS).execute()
                    db.deleteFrom(INFLATION_OBSERVATION).execute()
                    db.deleteFrom(INFLATION_DEFERRAL).execute()
                    db.deleteFrom(INFLATION_BATCH).execute()
                    if (keepStationSettings) {
                        db.update(INFLATION_STATION).set(INFLATION_STATION.COMPLETED, 0L)
                            .setNull(INFLATION_STATION.UNDO_ID).setNull(INFLATION_STATION.LAST_COLOR).execute()
                    } else {
                        db.deleteFrom(INFLATION_STATION).execute()
                        db.deleteFrom(INFLATION_STOCK).execute()
                    }
                    db.deleteFrom(DUPLICATE_REPORT).execute()
                    db.deleteFrom(BALLOON).execute()
                }
            }
        }
    }
}
