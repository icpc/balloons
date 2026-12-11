package org.icpclive.balloons.inflation

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.icpclive.balloons.event.State
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.time.Duration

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

internal class InflationDemand(
    state: State,
    private val palette: InflationPalette,
) {
    private val problemColors = state.contest.problems.associate { it.id to palette.key(it.color) }
    private val spbTeams = state.contest.teams.filter { it.hall == "spb" }.mapTo(mutableSetOf()) { it.id }
    private val requests =
        state.balloons.values.asSequence()
            .filter { !it.isFTS && it.teamId in spbTeams }
            .groupBy { problemColors[it.problemId] }
    val unassigned = requests[null]?.size ?: 0

    fun queue(
        stock: Map<String, Int>,
        produced: Map<String, Long>,
        active: List<InflationBatch>,
        deferrals: Map<String, Long>,
        previous: String?,
    ): List<ColorQueue> {
        val keys = palette.colors.keys + problemColors.values.filterNotNull() + stock.keys + active.map { it.color } + produced.keys
        val reserved = active.groupingBy { it.color }.fold(0L) { total, batch -> total + batch.planned }
        val oldest = mutableMapOf<String, Duration>()
        return keys.map { key ->
            val times = requests[key].orEmpty()
            val covered = (stock[key] ?: 0).toLong() + (produced[key] ?: 0) + (reserved[key] ?: 0)
            val remaining = (times.size - covered).coerceAtLeast(0).toInt()
            if (remaining > 0) oldest[key] = times.sortedBy { it.time }[covered.toInt()].time
            val label = palette.label(key)
            ColorQueue(key, label.ru, label.en, stock[key] ?: 0, remaining, deferrals[key] ?: 0)
        }.sortedWith(
            compareByDescending<ColorQueue> { it.remaining }.thenByDescending { it.color == previous }
                .thenBy { oldest[it.color] }.thenBy { it.color },
        )
    }
}
