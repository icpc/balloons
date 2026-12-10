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
    val byTime = compareBy<Candidate>({ it.balloon.time }, { it.balloon.runId })
    val first = candidates.minWithOrNull(byTime) ?: return emptyList()
    candidates.removeAll { it.seat.hall != first.seat.hall }
    val carried = active.mapNotNull(::mapped).filter { it.seat.hall == first.seat.hall }
    val chosen = mutableListOf<Balloon>()
    val seed =
        carried.ifEmpty {
            chosen.add(first.balloon)
            candidates.remove(first)
            listOf(first)
        }
    var currentRow = seed.minWith(byTime).seat.row
    val colorCounts = seed.groupingBy { it.color }.eachCount().toMutableMap()
    val seedSeats = seed.map { it.seat }.distinct()
    val distances = candidates.map { it.seat }.distinct().associateWith { seat -> seedSeats.maxOf { it.distanceTo(seat) } }.toMutableMap()
    while (chosen.size < count && candidates.isNotEmpty()) {
        val next =
            candidates.minWith(
                compareBy<Candidate> { it.seat.row != currentRow }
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
