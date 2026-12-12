package org.icpclive.balloons.inflation

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.icpclive.balloons.event.Problem
import org.icpclive.cds.util.getLogger
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.exists
import kotlin.io.path.readText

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
    private val reported = ConcurrentHashMap.newKeySet<Pair<String, String>>()
    private val lookup =
        buildMap {
            for (entry in entries) {
                val canonical = entry.hex.lowercase()
                require(canonical.length == 7 && canonical.matches(rgb)) { "Invalid inflation color: ${entry.hex}" }
                for (hex in entry.aliases + canonical) {
                    val alias = hex.lowercase()
                    require(alias.matches(rgb)) { "Invalid inflation color alias: $hex" }
                    require(put(alias.take(7), canonical) == null) { "Duplicate inflation color or alias: $hex" }
                }
            }
        }
    val colors = entries.map { it.copy(hex = it.hex.lowercase()) }.associateBy { it.hex }

    fun key(value: String?): String? {
        val hex = value?.lowercase()?.takeIf { it.matches(rgb) }?.take(7) ?: return null
        return lookup[hex] ?: hex
    }

    internal fun problemKey(problem: Problem): String? {
        val color = problem.color ?: return null
        val key = key(color)
        // Both stations poll the same palette. Report each issue only once per problem and shade.
        if ((key == null || key !in colors) && reported.add(problem.id to (key ?: color))) {
            if (key == null) {
                logger.warning { "Problem ${problem.id} has invalid balloon color '$color'. Waiting for a valid RGB value." }
            } else {
                logger.warning {
                    "Problem ${problem.id} uses unknown color $key. Keeping separate stock until configured in inflation-colors.json."
                }
            }
        }
        return key
    }

    // A guessed name can send an operator to the wrong physical bin.
    fun label(key: String): PaletteColor = colors[key] ?: PaletteColor(key, "", "Вне палитры · $key", "Not in palette · $key")

    companion object {
        private val logger by getLogger()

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
