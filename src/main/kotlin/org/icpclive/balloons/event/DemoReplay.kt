package org.icpclive.balloons.event

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.readText
import kotlin.math.ceil
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

@Serializable
data class ReplayStatus(
    val generation: String,
    val elapsedMs: Long,
    val durationMs: Long,
    val released: Int,
    val total: Int,
)

/** EventStream serializes access to the clock, cursor and corresponding delivery state. */
class DemoReplay(
    source: State,
    length: Duration = 10.minutes,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    val contest = source.contest.copy(seats = source.contest.seats.withRows())
    private val ordered = source.balloons.values.sortedWith(compareBy<Balloon> { it.time }.thenBy { it.runId })
    private val durationMs = length.inWholeMilliseconds.also { require(it > 0) }
    private val lastTime = (ordered.lastOrNull()?.time?.inWholeMilliseconds ?: 0L).coerceAtLeast(1)
    private val dueAt = ordered.map { ceil(it.time.inWholeMilliseconds.coerceAtLeast(0).toDouble() / lastTime * durationMs).toLong() }
    private var generation = ""
    private var started = 0L
    private var cursor = 0

    fun restart() {
        generation = UUID.randomUUID().toString()
        started = nowMs()
        cursor = 0
    }

    private fun elapsed() = (nowMs() - started).coerceIn(0, durationMs)

    suspend fun releaseDue(emit: suspend (Balloon) -> Unit) {
        val elapsed = elapsed()
        while (cursor < ordered.size && dueAt[cursor] <= elapsed) {
            val original = ordered[cursor]
            emit(original.copy(runId = "$generation/${original.runId}", takenBy = null, delivered = false, batchId = null, pickupId = null))
            cursor++
        }
    }

    fun status() = ReplayStatus(generation, elapsed(), durationMs, cursor, ordered.size)

    companion object {
        fun load(path: Path): DemoReplay = DemoReplay(Json.decodeFromString<State>(path.readText()))
    }
}
