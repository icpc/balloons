package org.icpclive.balloons.event

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.icpclive.balloons.inflation.DeliveryStock
import org.icpclive.balloons.inflation.INFLATION_HALL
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
    val color: String?,
)

private val byTime = compareBy<Candidate>({ it.balloon.time }, { it.balloon.runId })

@Serializable
data class BatchAvailability(
    val hall: String,
    val count: Int,
)

internal fun String?.isSpecificHall(): Boolean = !isNullOrBlank() && trim().lowercase() !in setOf("all", "all halls", "null", "*")

private class BatchCandidates(
    state: State,
    val hall: String,
    stock: DeliveryStock?,
    active: List<Balloon> = emptyList(),
) {
    val available: List<Candidate>
    val carried: List<Candidate>
    val hallStock: DeliveryStock?

    init {
        val seats = state.contest.seats.associateBy { it.hall to it.place }
        val teams = state.contest.teams.associateBy { it.id }
        val problems = state.contest.problems.associateBy { it.id }

        fun mapped(balloon: Balloon): Candidate? {
            val team = teams[balloon.teamId] ?: return null
            if (hall != team.hall) return null
            val seat = seats[team.hall to team.displayName] ?: return null
            val color =
                if (team.hall == INFLATION_HALL && stock != null) {
                    stock.problemColors[balloon.problemId]
                } else {
                    problems[balloon.problemId]?.color?.lowercase() ?: balloon.problemId
                }
            return Candidate(balloon, seat, color)
        }

        available =
            state.balloons.values.asSequence()
                .filter { !it.isFTS && !it.delivered && it.takenBy == null }
                .mapNotNull(::mapped)
                .filter { stock == null || it.seat.hall != INFLATION_HALL || (stock.free[it.color] ?: 0L) > 0 }
                .toList()
        carried = active.mapNotNull(::mapped)
        hallStock = stock?.takeIf { hall == INFLATION_HALL }
    }
}

private fun List<Candidate>.capacity(free: Map<String, Long>?): Int {
    if (free == null) return size
    val demand = groupingBy { it.color }.eachCount()
    return demand.entries.sumOf { (color, count) -> minOf(count.toLong(), free[color] ?: 0L).toInt() }
}

fun State.batchAvailability(
    hall: String,
    stock: DeliveryStock? = null,
): BatchAvailability {
    if (!hall.isSpecificHall()) return BatchAvailability(hall, 0)
    val pool = BatchCandidates(this, hall, stock)
    return BatchAvailability(pool.hall, pool.available.capacity(pool.hallStock?.free))
}

private fun List<Candidate>.batchStart(
    count: Int,
    rowPriorities: Map<Int, Map<Int, Int>>,
    free: Map<String, Long>?,
): Candidate {
    val segments = groupBy { it.seat.row }
    val perSegment = segments.mapValues { (_, runs) -> runs.capacity(free) }
    val withFacingSegment =
        segments.mapValues { (row, runs) ->
            val facing = rowPriorities[row].orEmpty().filterValues { it == FACING_SEGMENT }.keys.mapNotNull(segments::get)
            facing.maxOfOrNull { (runs + it).capacity(free) } ?: perSegment.getValue(row)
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
    hall: String,
    active: List<Balloon> = emptyList(),
    stock: DeliveryStock? = null,
): List<Balloon> {
    if (count < 1 || !hall.isSpecificHall()) return emptyList()
    if (active.any { carried -> contest.teams.none { it.id == carried.teamId && it.hall == hall } }) return emptyList()
    val pool = BatchCandidates(this, hall, stock, active)
    val candidates = pool.available.toMutableList()
    if (candidates.isEmpty()) return emptyList()
    val free = pool.hallStock?.free?.toMutableMap()
    val byStock =
        compareByDescending<Candidate> { free?.get(it.color) ?: 0L }
            .thenBy { pool.hallStock?.queueRank?.get(it.color) ?: Int.MAX_VALUE }
    val chosen = mutableListOf<Balloon>()

    fun take(next: Candidate) {
        chosen.add(next.balloon)
        candidates.remove(next)
        if (free != null) {
            val color = checkNotNull(next.color)
            val left = free.getValue(color) - 1
            free[color] = left
            if (left == 0L) candidates.removeAll { it.color == color }
        }
    }

    val seed =
        pool.carried.ifEmpty {
            val anchor = candidates.batchStart(count, contest.rowPriorities, free)
            val first =
                if (free == null) {
                    anchor
                } else {
                    candidates.filter { it.seat.row == anchor.seat.row }.minWith(byStock.then(byTime))
                }
            take(first)
            listOf(first)
        }
    var currentRow = seed.minWith(byTime).seat.row
    val colorCounts = seed.groupingBy { it.color }.eachCount().toMutableMap()
    val seedSeats = seed.map { it.seat }.distinct()
    val distances = candidates.map { it.seat }.distinct().associateWith { seat -> seedSeats.maxOf { it.distanceTo(seat) } }.toMutableMap()
    while (chosen.size < count && candidates.isNotEmpty()) {
        val ranks = contest.rowPriorities[currentRow].orEmpty()
        val byRoute = compareBy<Candidate> { ranks[it.seat.row] ?: 0 }.thenBy { distances.getValue(it.seat) }
        val next =
            if (free == null) {
                candidates.minWith(byRoute.thenByDescending { colorCounts[it.color] ?: 0 }.then(byTime))
            } else {
                val row = candidates.minWith(byRoute.then(byTime)).seat.row
                candidates.filter { it.seat.row == row }.minWith(byStock.thenBy { distances.getValue(it.seat) }.then(byTime))
            }
        take(next)
        colorCounts[next.color] = (colorCounts[next.color] ?: 0) + 1
        currentRow = next.seat.row
        distances.replaceAll { seat, distance -> maxOf(distance, next.seat.distanceTo(seat)) }
    }
    return chosen
}

private fun Seat.distanceTo(other: Seat) = hypot(x - other.x, y - other.y)
