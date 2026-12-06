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
)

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
): List<Balloon> {
    if (count < 1) return emptyList()
    val seats = contest.seats.associateBy { it.hall to it.place }
    val teams = contest.teams.associateBy { it.id }
    val problems = contest.problems.associateBy { it.id }
    val candidates =
        balloons.values.mapNotNull { balloon ->
            if (balloon.isFTS || balloon.delivered || balloon.takenBy != null) return@mapNotNull null
            val team = teams[balloon.teamId] ?: return@mapNotNull null
            if (hall != null && hall != team.hall) return@mapNotNull null
            val seat = seats[team.hall to team.displayName] ?: return@mapNotNull null
            Candidate(balloon, seat, problems[balloon.problemId]?.color?.lowercase() ?: balloon.problemId)
        }.toMutableList()
    val byTime = compareBy<Candidate>({ it.balloon.time }, { it.balloon.runId })
    val first = candidates.minWithOrNull(byTime) ?: return emptyList()
    candidates.removeAll { it == first || it.seat.hall != first.seat.hall }
    val chosen = mutableListOf(first)
    val colorCounts = mutableMapOf(first.color to 1)
    val distances = mutableMapOf<Seat, Double>()
    while (chosen.size < count && candidates.isNotEmpty()) {
        val last = chosen.last().seat
        for (seat in candidates.map { it.seat }.distinct()) {
            distances[seat] = maxOf(distances[seat] ?: 0.0, hypot(last.x - seat.x, last.y - seat.y))
        }
        val next =
            candidates.minWith(
                compareBy<Candidate> { distances.getValue(it.seat) }
                    .thenByDescending { colorCounts[it.color] ?: 0 }
                    .then(byTime),
            )
        candidates.remove(next)
        chosen.add(next)
        colorCounts[next.color] = (colorCounts[next.color] ?: 0) + 1
    }
    return chosen.map { it.balloon }
}
