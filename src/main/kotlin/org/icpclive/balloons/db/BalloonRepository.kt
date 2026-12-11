package org.icpclive.balloons.db

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.reactive.awaitFirstOrNull
import kotlinx.coroutines.reactive.awaitSingle
import kotlinx.coroutines.withContext
import org.icpclive.balloons.db.tables.references.BALLOON
import org.icpclive.balloons.db.tables.references.INFLATION_BATCH
import org.icpclive.balloons.db.tables.references.INFLATION_DEFERRAL
import org.icpclive.balloons.db.tables.references.INFLATION_GUARD
import org.icpclive.balloons.db.tables.references.INFLATION_OBSERVATION
import org.icpclive.balloons.db.tables.references.INFLATION_STATION
import org.icpclive.balloons.db.tables.references.INFLATION_STOCK
import org.icpclive.balloons.db.tables.references.VOLUNTEER
import org.icpclive.balloons.event.Balloon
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
    /**
     * @return record containing delivery status (`BALLOON.DELIVERED`) and responsible volunteer login (`VOLUNTEER.LOGIN`)
     */
    suspend fun getDelivery(balloon: Balloon): Record? =
        jooq.select(BALLOON.DELIVERED, BALLOON.BATCH_ID, BALLOON.VOLUNTEER_ID, VOLUNTEER.LOGIN)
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
    ): Boolean =
        try {
            jooq.mergeInto(BALLOON)
                .using(jooq.selectOne())
                .on(
                    BALLOON.PROBLEM_ID.eq(balloon.problemId),
                    BALLOON.TEAM_ID.eq(balloon.teamId),
                )
                .whenMatchedAnd(BALLOON.VOLUNTEER_ID.isNull.or(BALLOON.VOLUNTEER_ID.eq(volunteerId)))
                .thenUpdate().set(BALLOON.VOLUNTEER_ID, volunteerId)
                .whenNotMatchedThenInsert()
                .set(BALLOON.PROBLEM_ID, balloon.problemId)
                .set(BALLOON.TEAM_ID, balloon.teamId)
                .set(BALLOON.VOLUNTEER_ID, volunteerId)
                .awaitSingle() > 0
        } catch (_: IntegrityConstraintViolationException) {
            false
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
            .where(
                BALLOON.PROBLEM_ID.eq(balloon.problemId),
                BALLOON.TEAM_ID.eq(balloon.teamId),
                BALLOON.VOLUNTEER_ID.eq(volunteerId),
                BALLOON.DELIVERED.eq(false),
            )
            .awaitSingle() > 0

    /**
     * @return `true` if balloon is delivered (even if it already was), `false` otherwise
     */
    suspend fun deliverBalloon(
        balloon: Balloon,
        volunteerId: Long,
    ): Boolean =
        jooq.update(BALLOON)
            .set(BALLOON.DELIVERED, true)
            .where(
                BALLOON.PROBLEM_ID.eq(balloon.problemId),
                BALLOON.TEAM_ID.eq(balloon.teamId),
                BALLOON.VOLUNTEER_ID.eq(volunteerId),
            )
            .awaitSingle() > 0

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
                        """merge into balloon b using (values (cast(? as varchar), cast(? as varchar), cast(? as bigint), cast(? as varchar)))
                   s(team, problem, owner_id, batch)
                   on b.team_id = s.team and b.problem_id = s.problem
                   when matched and b.volunteer_id is null and b.delivered = false
                       then update set volunteer_id = s.owner_id, batch_id = s.batch
                   when not matched then insert (team_id, problem_id, volunteer_id, batch_id)
                       values (s.team, s.problem, s.owner_id, s.batch)"""
                    }
                connection.prepareStatement(sql).use { statement ->
                    val success =
                        balloons.all {
                            statement.setString(1, it.teamId)
                            statement.setString(2, it.problemId)
                            statement.setLong(3, volunteerId)
                            statement.setString(4, batchId)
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
                    db.deleteFrom(BALLOON).execute()
                }
            }
        }
    }
}
