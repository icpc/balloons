package org.icpclive.balloons.event

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Path
import kotlin.io.path.notExists
import kotlin.io.path.readText
import kotlin.math.hypot

@Serializable
data class Seat(
    val place: String,
    val x: Double,
    val y: Double,
    val hall: String? = null,
    val row: Int? = null,
)

/** Assign the same row ID to consecutive tables up to the next aisle, including tables without runs. */
internal fun List<Seat>.withRows(): List<Seat> {
    var nextRow = 0
    return groupBy { it.hall }.values.flatMap { hall ->
        val lines = hall.groupBy { it.y }.values.map { line -> line.sortedBy { it.x } }
        val spacing = lines.flatMap { line -> line.zipWithNext { a, b -> b.x - a.x } }.minOrNull() ?: 0.0
        lines.flatMap { line ->
            var row = nextRow++
            line.mapIndexed { index, seat ->
                if (index > 0 && seat.x - line[index - 1].x > 1.5 * spacing) row = nextRow++
                seat.copy(row = row)
            }
        }
    }
}

// Lower ranks come first. Rows elsewhere in the hall are omitted from the map and have rank zero.
private const val SAME_SEGMENT = -3
private const val FACING_SEGMENT = -2
private const val ALONG_AISLE = -1
private const val BACK_TO_BACK = 1

/** Only segments on this line and its immediate neighbors need entries. */
internal fun List<Seat>.rowPriorities(): Map<Int, Map<Int, Int>> =
    buildMap {
        for (hall in groupBy { it.hall }.values) {
            val lines = hall.groupBy { it.y }.toSortedMap()
            val heights = lines.keys.toList()
            val gaps = heights.zipWithNext { a, b -> b - a }
            val narrowLimit = (gaps.minOrNull() ?: 0.0) * 1.5
            val hasWideAisle = gaps.any { it > narrowLimit }
            val segments =
                lines.values.map { line ->
                    line.filter { it.row != null }.groupBy { it.row!! }.mapValues { (_, tables) ->
                        tables.minOf { it.x }..tables.maxOf { it.x }
                    }
                }
            for ((i, line) in segments.withIndex()) {
                for ((row, span) in line) {
                    val ranks = line.keys.associateWith { if (it == row) SAME_SEGMENT else ALONG_AISLE }.toMutableMap()
                    for (j in listOf(i - 1, i + 1)) {
                        val neighbor = segments.getOrNull(j) ?: continue
                        val backToBack = hasWideAisle && gaps[minOf(i, j)] <= narrowLimit
                        for ((other, opposite) in neighbor) {
                            ranks[other] =
                                when {
                                    backToBack -> BACK_TO_BACK
                                    span.start <= opposite.endInclusive && opposite.start <= span.endInclusive -> FACING_SEGMENT
                                    else -> ALONG_AISLE
                                }
                        }
                    }
                    put(row, ranks)
                }
            }
        }
    }

fun loadSeating(path: Path): List<Seat> {
    if (path.notExists()) return emptyList()
    val seats = Json.decodeFromString<List<Seat>>(path.readText())
    require(seats.all { it.place.isNotBlank() && it.x.isFinite() && it.y.isFinite() }) { "Invalid place or coordinates in $path" }
    require(seats.distinctBy { it.hall to it.place }.size == seats.size) { "Duplicate place in $path" }
    require(seats.distinctBy { Triple(it.hall, it.x, it.y) }.size == seats.size) { "Duplicate coordinates in $path" }
    return seats
}

private data class Candidate(
    val balloon: Balloon,
    val seat: Seat,
    val color: String,
)

private val byTime = compareBy<Candidate>({ it.balloon.time }, { it.balloon.runId })

private fun List<Candidate>.batchStart(
    count: Int,
    rowPriorities: Map<Int, Map<Int, Int>>,
): Candidate {
    val perSegment = groupingBy { it.seat.row }.eachCount()
    val withFacingSegment =
        perSegment.mapValues { (row, available) ->
            val facing = rowPriorities[row].orEmpty().filterValues { it == FACING_SEGMENT }.keys
            available + (facing.maxOfOrNull { perSegment[it] ?: 0 } ?: 0)
        }
    return minWith(
        compareByDescending<Candidate> { perSegment.getValue(it.seat.row) >= count }
            .thenByDescending { minOf(count, withFacingSegment.getValue(it.seat.row)) }
            .thenByDescending { minOf(count, perSegment.getValue(it.seat.row)) }
            .then(byTime),
    )
}

fun State.selectBatch(
    count: Int,
    hall: String?,
    active: List<Balloon> = emptyList(),
): List<Balloon> {
    if (count < 1) return emptyList()
    val seats = contest.seats.associateBy { it.hall to it.place }
    val teams = contest.teams.associateBy { it.id }
    val problems = contest.problems.associateBy { it.id }

    fun mapped(balloon: Balloon): Candidate? {
        val team = teams[balloon.teamId] ?: return null
        if (hall != null && hall != team.hall) return null
        val seat = seats[team.hall to team.displayName] ?: return null
        return Candidate(balloon, seat, problems[balloon.problemId]?.color?.lowercase() ?: balloon.problemId)
    }

    val candidates = balloons.values.filter { !it.isFTS && !it.delivered && it.takenBy == null }.mapNotNull(::mapped).toMutableList()
    val oldest = candidates.minWithOrNull(byTime) ?: return emptyList()
    candidates.removeAll { it.seat.hall != oldest.seat.hall }
    val carried = active.mapNotNull(::mapped).filter { it.seat.hall == oldest.seat.hall }
    val chosen = mutableListOf<Balloon>()
    val seed =
        carried.ifEmpty {
            val first = candidates.batchStart(count, contest.rowPriorities)
            chosen.add(first.balloon)
            candidates.remove(first)
            listOf(first)
        }
    var currentRow = seed.minWith(byTime).seat.row
    val colorCounts = seed.groupingBy { it.color }.eachCount().toMutableMap()
    val seedSeats = seed.map { it.seat }.distinct()
    val distances = candidates.map { it.seat }.distinct().associateWith { seat -> seedSeats.maxOf { it.distanceTo(seat) } }.toMutableMap()
    while (chosen.size < count && candidates.isNotEmpty()) {
        val ranks = contest.rowPriorities[currentRow].orEmpty()
        val next =
            candidates.minWith(
                compareBy<Candidate> { ranks[it.seat.row] ?: 0 }
                    .thenBy { distances.getValue(it.seat) }
                    .thenByDescending { colorCounts[it.color] ?: 0 }
                    .then(byTime),
            )
        candidates.remove(next)
        chosen.add(next.balloon)
        colorCounts[next.color] = (colorCounts[next.color] ?: 0) + 1
        currentRow = next.seat.row
        distances.replaceAll { seat, distance -> maxOf(distance, next.seat.distanceTo(seat)) }
    }
    return chosen
}

private fun Seat.distanceTo(other: Seat) = hypot(x - other.x, y - other.y)
