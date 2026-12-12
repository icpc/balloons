package org.icpclive.balloons.event

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import org.icpclive.cds.api.Color
import org.icpclive.cds.ktor.NetworkSettings
import org.icpclive.cds.ktor.createHttpClient
import org.icpclive.cds.ktor.setupAuth
import org.icpclive.cds.plugins.clics.ClicsFeed
import org.icpclive.cds.plugins.clics.ClicsSettings
import org.icpclive.cds.settings.CDSSettings
import org.icpclive.cds.settings.UrlOrLocalPath
import org.icpclive.cds.util.getLogger
import org.icpclive.clics.FeedVersion
import org.icpclive.clics.clicsEventsSerializersModule
import org.icpclive.clics.objects.Award
import org.icpclive.clics.objects.Judgement
import org.icpclive.clics.objects.JudgementType
import org.icpclive.clics.objects.Submission
import kotlin.time.Duration.Companion.seconds
import org.icpclive.clics.objects.Problem as ClicsProblem

internal data class TeamProblem(
    val teamId: String,
    val problemId: String,
)

internal val Balloon.teamProblem get() = TeamProblem(teamId, problemId)

/** Read the same contest and use the same credentials as the configured event feed. */
class CdsRest private constructor(
    private val base: UrlOrLocalPath.Url,
    private val network: NetworkSettings,
    private val feed: ClicsFeed,
) {
    private val json =
        Json {
            ignoreUnknownKeys = true
            explicitNulls = false
            serializersModule = clicsEventsSerializersModule(FeedVersion.valueOf(feed.feedVersion.name), "")
        }

    companion object {
        private val logger by getLogger()

        fun from(settings: CDSSettings): CdsRest? {
            if (settings !is ClicsSettings || settings.emulation != null || settings.previousDays.isNotEmpty()) return null
            val feed = settings.feeds.singleOrNull() ?: return null
            val url = feed.source as? UrlOrLocalPath.Url ?: return null
            val path = feed.eventFeedPath ?: "contests/${feed.contestId}"
            val base = if (path.isEmpty()) url else url.subDir(path)
            return CdsRest(base, settings.network, feed)
        }
    }

    internal fun updates() = liveClicsUpdates(base.subDir(feed.eventFeedName), network, json)

    internal suspend fun poll(stream: EventStream) {
        network.createHttpClient { expectSuccess = true }.use { client ->
            coroutineScope {
                launch {
                    pollEveryFiveSeconds("problems") {
                        val problems = client.list<ClicsProblem>("problems")
                        stream.updateColors(problems.mapNotNull { p -> p.rgb?.let(Color::normalize)?.let { p.id to it.value } }.toMap())
                    }
                }
                launch { pollEveryFiveSeconds("awards") { refreshAwards(client, stream) } }
            }
        }
    }

    private suspend inline fun <reified T> HttpClient.list(resource: String): List<T> =
        json.decodeFromString(get(base.subDir(resource).value) { setupAuth(base.auth) }.bodyAsText())

    private suspend fun refreshAwards(
        client: HttpClient,
        stream: EventStream,
    ) {
        val winners =
            client.list<Award>("awards")
                .filter { it.id.startsWith("first-to-solve-") }
                .associate { it.id.removePrefix("first-to-solve-") to it.teamIds.toSet() }
        val request = stream.recoveriesNeeded(winners)
        val accepted =
            if (request.isEmpty()) {
                emptyMap()
            } else {
                try {
                    recoverAccepted(client, request.keys)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Awards are still authoritative if the submission history is temporarily unavailable.
                    logger.warning { "Cannot recover missing CDS submissions: ${e.message}" }
                    null
                }
            }
        stream.updateAwards(winners, request, accepted)
    }

    private suspend fun recoverAccepted(
        client: HttpClient,
        keys: Set<TeamProblem>,
    ): Map<TeamProblem, Balloon> {
        val submissions = client.list<Submission>("submissions")
        val judgements =
            client.list<Judgement>("judgements").filter { it.current != false }
                .groupBy { it.submissionId }.mapValues { (_, attempts) -> attempts.maxBy { it.startContestTime } }
        val solvedTypes = client.list<JudgementType>("judgement-types").filter { it.solved }.mapTo(mutableSetOf()) { it.id }
        return submissions.mapNotNull { submission ->
            val team = submission.teamId ?: return@mapNotNull null
            val judgement = judgements[submission.id] ?: return@mapNotNull null
            val solved = (judgement.judgementTypeId ?: judgement.simplifiedJudgementTypeId) in solvedTypes
            if (solved && TeamProblem(team, submission.problemId) in keys) {
                Balloon(submission.id, false, team, submission.problemId, submission.contestTime)
            } else {
                null
            }
        }.groupBy { it.teamProblem }.mapValues { (_, runs) -> runs.minWith(compareBy({ it.time }, { it.runId })) }
    }

    private suspend fun pollEveryFiveSeconds(
        resource: String,
        refresh: suspend () -> Unit,
    ) {
        while (true) {
            try {
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warning { "CDS reconciliation failed for $resource: ${e.message}" }
            }
            delay(5.seconds)
        }
    }
}
