package org.icpclive.balloons.inflation

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.icpclive.balloons.event.State
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.time.Duration

const val INFLATION_HALL = "spb"

data class StockAtPickup(
    val tracked: Boolean,
    val color: String? = null,
)

@Serializable
data class PaletteColor(
    val hex: String,
    val cameraName: String,
    val ru: String,
    val en: String,
    val aliases: List<String> = emptyList(),
)

private val rgb = Regex("#[0-9a-f]{6}([0-9a-f]{2})?")

class InflationPalette(
    entries: List<PaletteColor>,
) {
    val colors = entries.associateBy { it.hex }
    private val lookup =
        buildMap {
            for (entry in entries) {
                require(entry.hex.matches(Regex("#[0-9a-f]{6}")))
                for (hex in entry.aliases + entry.hex) {
                    val key = hex.lowercase()
                    require(key.matches(rgb) && put(key.take(7), entry.hex) == null) { "Duplicate or invalid inflation color: $hex" }
                }
            }
        }

    fun key(value: String?): String? {
        val hex = value?.lowercase()?.takeIf { it.matches(rgb) }?.take(7) ?: return null
        return lookup[hex] ?: hex
    }

    // An unlisted contest shade keeps its own stock and queue. Its nearest name is only a display hint.
    fun label(key: String): PaletteColor {
        colors[key]?.let { return it }

        fun distance(hex: String): Int =
            listOf(1, 3, 5).sumOf { offset ->
                val difference = hex.substring(offset, offset + 2).toInt(16) - key.substring(offset, offset + 2).toInt(16)
                difference * difference
            }
        val nearest = colors.values.minByOrNull { distance(it.hex) }
        return PaletteColor(key, "", "${nearest?.ru.orEmpty()} · $key", "${nearest?.en.orEmpty()} · $key")
    }

    companion object {
        fun load(path: Path? = null): InflationPalette {
            val data =
                if (path?.exists() == true) {
                    path.readText()
                } else {
                    checkNotNull(javaClass.getResource("/inflation-colors.json")).readText()
                }
            return InflationPalette(Json.decodeFromString<List<PaletteColor>>(data))
        }
    }
}

@Serializable
data class InflationBatch(
    val id: String,
    val station: Long,
    val color: String,
    val planned: Int,
    val confirmed: Int,
)

@Serializable
data class ColorQueue(
    val color: String,
    val ru: String,
    val en: String,
    val stock: Int,
    val remaining: Int,
    val deferredFor: Long,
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
    val problemColors = state.contest.problems.associate { it.id to palette.key(it.color) }
    private val spbTeams = state.contest.teams.filter { it.hall == INFLATION_HALL }.mapTo(mutableSetOf()) { it.id }
    private val requests =
        state.balloons.values.asSequence()
            .filter { !it.isFTS && it.teamId in spbTeams }
            .groupBy { problemColors[it.problemId] }

    // Old delivery rows may have neither a recorded color nor a batch. The feed identifies ordinary manual pickups.
    private val legacyIssued by lazy {
        requests.values.asSequence().flatten().filter { it.takenBy != null || it.delivered }.map { it.teamId to it.problemId }.toHashSet()
    }

    fun legacyColor(
        team: String,
        problem: String,
        batched: Boolean,
    ): String? = if (team in spbTeams && (batched || (team to problem) in legacyIssued)) problemColors[problem] else null

    fun unassigned(issued: Set<Pair<String, String>>): Int = requests[null].orEmpty().count { (it.teamId to it.problemId) !in issued }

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
        free: Map<String, Long>,
        issued: Set<Pair<String, String>>,
        active: List<InflationBatch>,
        deferrals: Map<String, Long>,
        previous: String?,
    ): List<ColorQueue> {
        val keys = palette.colors.keys + free.keys + active.map { it.color }
        val reserved = active.groupingBy { it.color }.fold(0L) { total, batch -> total + batch.planned }
        val oldest = mutableMapOf<String, Duration>()
        return keys.map { key ->
            // A recalled solve can disappear from demand while its balloon still uses stock.
            val pending = requests[key].orEmpty().filterNot { (it.teamId to it.problemId) in issued }
            val covered = (free[key] ?: 0) + (reserved[key] ?: 0)
            val remaining = if (pending.isEmpty()) 0 else (pending.size - covered).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
            if (remaining > 0) oldest[key] = pending.sortedBy { it.time }[covered.coerceAtLeast(0).toInt()].time
            val label = palette.label(key)
            ColorQueue(key, label.ru, label.en, stock[key] ?: 0, remaining, deferrals[key] ?: 0)
        }.sortedWith(
            compareByDescending<ColorQueue> { it.remaining }.thenByDescending { it.color == previous }
                .thenBy { oldest[it.color] }.thenBy { it.color },
        )
    }
}
