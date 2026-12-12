package org.icpclive.balloons.inflation

import kotlinx.serialization.Serializable
import org.icpclive.balloons.event.State
import kotlin.time.Duration

const val INFLATION_HALL = "spb"

data class StockAtPickup(
    val tracked: Boolean,
    val color: String? = null,
)

@Serializable
data class InflationBatch(
    val id: String,
    val station: Long,
    val color: String,
    val planned: Int,
    val confirmed: Int,
    val preparation: Boolean = false,
)

@Serializable
data class ColorQueue(
    val color: String,
    val ru: String,
    val en: String,
    val stock: Int,
    val remaining: Int,
    val deferredFor: Long,
    val free: Long = 0,
    val lost: Long = 0,
    val target: Int = 0,
)

@Serializable
data class InflationView(
    val number: Long,
    val paused: Boolean,
    val batchSize: Int,
    val skipLength: Int,
    val colors: List<ColorQueue>,
    val unassigned: Int,
    val active: List<InflationBatch>,
    val undo: InflationBatch?,
    val preparing: Boolean,
    val revision: Long,
    val contestStarted: Boolean,
    val contestLoaded: Boolean,
)

data class DeliveryStock(
    val free: Map<String, Long>,
    val queueRank: Map<String, Int>,
    val problemColors: Map<String, String?>,
)

internal class InflationDemand(
    state: State,
    private val palette: InflationPalette,
) {
    val loaded = state.contest.loaded
    val problemColors = state.contest.problems.associate { it.id to palette.problemKey(it) }
    private val spbTeams = state.contest.teams.filter { it.hall == INFLATION_HALL }.mapTo(mutableSetOf()) { it.id }
    private val requests =
        state.balloons.values.asSequence()
            .filter { !it.isFTS && it.teamId in spbTeams }
            .groupBy { problemColors[it.problemId] }
    val unassigned = requests[null]?.size ?: 0

    // Old delivery rows may have neither a recorded color nor a batch. The feed identifies ordinary manual pickups.
    private val legacyIssued by lazy {
        requests.values.asSequence().flatten().filter { it.takenBy != null || it.delivered }.map { it.teamId to it.problemId }.toHashSet()
    }

    fun legacyColor(
        team: String,
        problem: String,
        batched: Boolean,
    ): String? = if (team in spbTeams && (batched || (team to problem) in legacyIssued)) problemColors[problem] else null

    fun free(
        stock: Map<String, Int>,
        produced: Map<String, Long>,
        issued: Map<String, Int>,
    ): Map<String, Long> {
        val keys = stock.keys + produced.keys + issued.keys + problemColors.values.filterNotNull()
        return keys.associateWith { color ->
            (stock[color] ?: 0).toLong() + (produced[color] ?: 0L) - (issued[color] ?: 0)
        }
    }

    fun queue(
        stock: Map<String, Int>,
        produced: Map<String, Long>,
        active: List<InflationBatch>,
        deferrals: Map<String, Long>,
        previous: String?,
        targets: Map<String, Int> = emptyMap(),
    ): List<ColorQueue> {
        val keys =
            palette.colors.keys + problemColors.values.filterNotNull() + stock.keys + active.map { it.color } + produced.keys + targets.keys
        val reserved = active.groupingBy { it.color }.fold(0L) { total, batch -> total + batch.planned }
        val oldest = mutableMapOf<String, Duration>()
        return keys.map { key ->
            val times = requests[key].orEmpty()
            val covered = ((stock[key] ?: 0).toLong() + (produced[key] ?: 0) + (reserved[key] ?: 0)).coerceAtLeast(0)
            val target = targets[key] ?: 0
            val remaining = (maxOf(target, times.size) - covered).coerceAtLeast(0).toInt()
            if (times.size > covered) oldest[key] = times.sortedBy { it.time }[covered.toInt()].time
            val label = palette.label(key)
            ColorQueue(key, label.ru, label.en, stock[key] ?: 0, remaining, deferrals[key] ?: 0, target = target)
        }.sortedWith(
            compareByDescending<ColorQueue> { it.remaining }.thenByDescending { it.color == previous }
                .thenBy { oldest[it.color] }.thenBy { it.color },
        )
    }
}
