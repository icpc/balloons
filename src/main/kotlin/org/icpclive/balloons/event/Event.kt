package org.icpclive.balloons.event

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
sealed interface Event {
    fun applyTo(state: State): State
}

@Serializable
@SerialName("reload")
data object Reload : Event {
    override fun applyTo(state: State) = state
}

@Serializable
@SerialName("contestUpdated")
data class ContestUpdated(
    val contest: Contest,
) : Event {
    override fun applyTo(state: State) = state.copy(contest = contest)
}

@Serializable
@SerialName("duplicatesUpdated")
data class DuplicatesUpdated(
    val duplicates: List<DuplicateReport>,
) : Event {
    override fun applyTo(state: State) = state.copy(duplicates = duplicates)
}

@Serializable
@SerialName("balloonUpdated")
data class BalloonUpdated(
    val balloon: Balloon,
) : Event {
    override fun applyTo(state: State) = state.copy(balloons = state.balloons.plus(balloon.runId to balloon))
}

@Serializable
@SerialName("balloonDeleted")
data class BalloonDeleted(
    val runId: String,
) : Event {
    override fun applyTo(state: State) = state.copy(balloons = state.balloons.minus(runId))
}
