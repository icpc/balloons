package org.icpclive.balloons.event

import kotlinx.serialization.Serializable

@Serializable
data class State(
    val contest: Contest,
    val balloons: Map<String, Balloon>,
    val duplicates: List<DuplicateReport> = emptyList(),
)

@Serializable
data class DuplicateReport(
    val id: Long,
    val teamId: String,
    val color: String,
    val reportedBy: String,
)
