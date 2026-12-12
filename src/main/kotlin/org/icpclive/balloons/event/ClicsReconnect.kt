package org.icpclive.balloons.event

import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readLine
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.icpclive.cds.ContestUpdate
import org.icpclive.cds.InfoUpdate
import org.icpclive.cds.RunUpdate
import org.icpclive.cds.api.ContestInfo
import org.icpclive.cds.api.RunId
import org.icpclive.cds.api.RunInfo
import org.icpclive.cds.api.RunResult
import org.icpclive.cds.api.toRunId
import org.icpclive.cds.ktor.NetworkSettings
import org.icpclive.cds.ktor.createHttpClient
import org.icpclive.cds.ktor.setupAuth
import org.icpclive.cds.plugins.clics.ClicsModel
import org.icpclive.cds.settings.UrlOrLocalPath
import org.icpclive.cds.util.getLogger
import org.icpclive.cds.util.onIdle
import org.icpclive.clics.events.Event
import org.icpclive.clics.events.EventToken
import org.icpclive.clics.events.StateEvent
import org.icpclive.clics.events.SubmissionEvent
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val logger by getLogger()

/** One full-history CLICS HTTP stream. Reconnecting never restarts the REST polls or the delivery queue. */
internal fun liveClicsUpdates(
    url: UrlOrLocalPath.Url,
    network: NetworkSettings,
    json: Json,
): Flow<ContestUpdate> =
    channelFlow {
        val history = ClicsHistory()
        send(InfoUpdate(ClicsModel().contestInfo))
        network.createHttpClient { expectSuccess = true }.use { client ->
            var attempt = 0L
            while (true) {
                attempt++
                logger.info { "Opening CLICS event feed, connection $attempt" }
                val complete =
                    try {
                        val events = client.events(url, json).onIdle<Event?>(1.seconds, afterFirst = true) { send(null) }
                        history.consume(events) { send(it) }
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        logger.warning { "CLICS feed interrupted (${e.javaClass.simpleName})" }
                        false
                    }
                if (complete) break
                logger.warning { "CLICS feed closed. Keeping current queue and reconnecting in 5 seconds" }
                delay(5.seconds)
            }
        }
    }

private fun HttpClient.events(
    url: UrlOrLocalPath.Url,
    json: Json,
): Flow<Event> =
    channelFlow {
        prepareGet(url.value) {
            setupAuth(url.auth)
            timeout {
                requestTimeoutMillis = Long.MAX_VALUE
                // The live-cds exporter writes a blank heartbeat at least once a minute.
                socketTimeoutMillis = 150_000
            }
        }.execute { response ->
            val input = response.bodyAsChannel()
            while (!input.isClosedForRead) {
                val line = input.readLine() ?: break
                if (line.isBlank()) continue
                val event =
                    try {
                        json.decodeFromString<Event>(line)
                    } catch (e: SerializationException) {
                        logger.warning { "Skipping malformed CLICS event (${e.javaClass.simpleName})" }
                        continue
                    }
                send(event)
            }
        }
    }

/** Only stable submission IDs and the last published values survive a connection. */
internal class ClicsHistory {
    private val published = mutableMapOf<RunId, RunInfo>()
    private var contest: ContestInfo? = null

    suspend fun consume(
        events: Flow<Event?>,
        publish: suspend (ContestUpdate) -> Unit,
    ): Boolean {
        // live-cds restarts its token counter at 1, and the new history can be shorter.
        val seen = mutableSetOf<EventToken>()
        val model = ClicsModel()
        var ready = false
        var finalized = false
        val removed = mutableSetOf<RunId>()
        var started: TimeSource.Monotonic.ValueTimeMark? = null

        suspend fun update(run: RunInfo) {
            // A deleted AC must no longer suppress the team's next accepted submission.
            val next = if (run.isHidden) run.copy(result = RunResult.InProgress(0.0)) else run
            if (published[next.id] != next) {
                publish(RunUpdate(next))
                published[next.id] = next
            }
        }

        suspend fun withdraw(id: RunId) {
            published[id]?.let { update(it.copy(isHidden = true)) }
        }

        suspend fun finishReplay() {
            if (ready) return
            val info = model.contestInfo
            if (info.teams.isEmpty() || info.problems.isEmpty()) return
            ready = true
            model.setContestInfoListener {
                if (contest != it) {
                    publish(InfoUpdate(it))
                    contest = it
                }
            }
            removed.forEach { withdraw(it) }
            removed.clear()
            model.setRunInfoListener(::update)
            logger.info { "CLICS replay complete. ${seen.size} tokens, ${published.size} known submissions" }
        }

        // Fold historical pending results and rejudges into the new model before attaching listeners.
        // A missing submission alone is not a withdrawal. The server can be partway through a restart.
        events.takeWhile { event ->
            if (event == null) {
                finishReplay()
                return@takeWhile true
            }
            val token = event.token
            if (token != null && !seen.add(token)) return@takeWhile true
            if (started == null) started = TimeSource.Monotonic.markNow()
            if (event is SubmissionEvent) {
                // A compacted history can contain a deletion without the original submission.
                val id = event.id.toRunId()
                if (event.data == null) {
                    if (ready) withdraw(id) else removed.add(id)
                } else {
                    removed.remove(id)
                }
            }
            model.processEvent(event)
            finalized = event is StateEvent && event.data.endOfUpdates != null
            // High traffic may leave no one-second gap after the initial history.
            if (finalized || (!ready && checkNotNull(started).elapsedNow() >= 15.seconds)) finishReplay()
            !finalized
        }.collect {}
        return finalized && ready
    }
}
