package org.icpclive.balloons.event

import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.icpclive.balloons.Language
import org.icpclive.balloons.auth.VolunteerPrincipal
import org.icpclive.balloons.auth.WebSocketAuthenticator
import org.icpclive.balloons.inflation.InflationAccess
import org.icpclive.balloons.inflation.InflationPalette
import org.icpclive.balloons.inflation.PaletteColor
import org.icpclive.cds.util.getLogger
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

@Serializable
data class UserInfo(
    val canRegister: Boolean? = null,
    val login: String? = null,
    val canAccess: Boolean? = null,
    val canManage: Boolean? = null,
    val canInflate: Boolean = false,
    val deliveryPalette: List<PaletteColor>? = null,
    val language: Language,
    val demoReplay: Boolean = false,
)

@Serializable
private data class DuplicateRequest(
    val teamId: String,
    val color: String,
)

@Serializable
private data class BatchRequest(
    val count: Int,
    val hall: String? = null,
    val batchId: String? = null,
    val expectedSize: Int = 0,
)

@Serializable
data class DeliveryStop(
    val place: String,
    val hall: String? = null,
)

fun Route.contestController(
    eventStream: EventStream,
    webSocketAuthenticator: WebSocketAuthenticator,
    lang: Language,
    disableRegistration: Boolean,
    inflationAccess: InflationAccess,
    palette: InflationPalette,
) {
    authenticate(optional = true) {
        get("/api/info") {
            val principal = call.principal<VolunteerPrincipal>()

            if (principal == null) {
                call.respond(UserInfo(canRegister = !disableRegistration, language = lang))
            } else {
                val volunteer = principal.volunteer
                val canViewMap = volunteer.canManage == true && volunteer.canAccess == true
                call.respond(
                    UserInfo(
                        login = volunteer.login,
                        canAccess = volunteer.canAccess,
                        canManage = volunteer.canManage,
                        canInflate = inflationAccess.allows(volunteer),
                        deliveryPalette = if (canViewMap) palette.colors.values.toList() else null,
                        language = lang,
                        demoReplay = eventStream.demoReplay != null && volunteer.canAccess == true,
                    ),
                )
            }
        }
    }

    authenticate {
        if (eventStream.demoReplay != null) {
            get("/api/demo-replay") {
                if (call.principal<VolunteerPrincipal>()!!.volunteer.canAccess != true) return@get call.respond(HttpStatusCode.Forbidden)
                call.respond(eventStream.replayStatus())
            }
            post("/api/demo-replay/{generation}/restart") {
                if (call.principal<VolunteerPrincipal>()!!.volunteer.canAccess != true) return@post call.respond(HttpStatusCode.Forbidden)
                val status = eventStream.restartReplay(call.parameters["generation"]!!)
                if (status == null) call.respond(HttpStatusCode.Conflict) else call.respond(status)
            }
        }
        post("/api/duplicates") {
            val user = call.principal<VolunteerPrincipal>()!!.volunteer
            if (user.canAccess != true) return@post call.respond(HttpStatusCode.Forbidden)
            val request = call.receive<DuplicateRequest>()
            val status =
                when (eventStream.reportDuplicate(request.teamId, request.color, user.login)) {
                    EventStream.ReportResult.CREATED -> HttpStatusCode.Created
                    EventStream.ReportResult.ALREADY_OPEN -> HttpStatusCode.Conflict
                    EventStream.ReportResult.INVALID -> HttpStatusCode.BadRequest
                }
            call.respond(status)
        }
        post("/api/duplicates/{id}/resolve") {
            val user = call.principal<VolunteerPrincipal>()!!.volunteer
            if (user.canAccess != true || user.canManage != true) return@post call.respond(HttpStatusCode.Forbidden)
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post call.respond(HttpStatusCode.BadRequest)
            call.respond(if (eventStream.resolveDuplicate(id)) HttpStatusCode.NoContent else HttpStatusCode.NotFound)
        }
        get("/api/batches/availability") {
            val user = call.principal<VolunteerPrincipal>()!!.volunteer
            if (user.canAccess != true) return@get call.respond(HttpStatusCode.Forbidden)
            call.respond(eventStream.batchAvailability(call.request.queryParameters["hall"]))
        }
        post("/api/batches") {
            val user = call.principal<VolunteerPrincipal>()!!.volunteer
            if (user.canAccess != true) return@post call.respond(HttpStatusCode.Forbidden)
            val request = call.receive<BatchRequest>()
            if (request.count <= 0) return@post call.respond(HttpStatusCode.BadRequest)
            val ok = eventStream.takeBatch(request.count, request.hall, user.id!!, user.login, request.batchId, request.expectedSize)
            call.respond(if (ok) HttpStatusCode.NoContent else HttpStatusCode.Conflict)
        }
        post("/api/batches/{id}/return") {
            val user = call.principal<VolunteerPrincipal>()!!.volunteer
            if (user.canAccess != true) return@post call.respond(HttpStatusCode.Forbidden)
            val ok = eventStream.returnBatch(call.parameters["id"]!!, user.id!!, user.login)
            call.respond(if (ok) HttpStatusCode.NoContent else HttpStatusCode.Conflict)
        }
        post("/api/batches/{id}/deliver-stop") {
            val user = call.principal<VolunteerPrincipal>()!!.volunteer
            if (user.canAccess != true) return@post call.respond(HttpStatusCode.Forbidden)
            val stop = call.receive<DeliveryStop>()
            val ok = eventStream.deliverBatch(call.parameters["id"]!!, user.id!!, user.login, stop)
            call.respond(if (ok) HttpStatusCode.NoContent else HttpStatusCode.Conflict)
        }
        post("/api/batches/{id}/deliver") {
            val user = call.principal<VolunteerPrincipal>()!!.volunteer
            if (user.canAccess != true) return@post call.respond(HttpStatusCode.Forbidden)
            val ok = eventStream.deliverBatch(call.parameters["id"]!!, user.id!!, user.login)
            call.respond(if (ok) HttpStatusCode.NoContent else HttpStatusCode.Conflict)
        }
    }

    webSocket("/api/balloons") {
        val principal =
            try {
                withTimeoutOrNull(AUTH_TIMEOUT) { webSocketAuthenticator.authenticate(this@webSocket) }
            } catch (_: ClosedReceiveChannelException) {
                return@webSocket
            } catch (_: IOException) {
                return@webSocket
            }

        if (principal == null) {
            send("""{"error": "access denied"}""")
            cancel()
            return@webSocket
        }

        val outgoingStream =
            eventStream.subscribe(this) { message ->
                // TODO: serialize whole message
                val frameContent =
                    when {
                        message.state != null -> jsonSerializer.encodeToString(message.state)
                        message.event != null -> jsonSerializer.encodeToString(message.event)
                        else -> throw IllegalArgumentException("invalid event: $message")
                    }

                send(frameContent)
            }

        try {
            incoming.consumeEach { frame ->
                if (frame !is Frame.Text) {
                    return@consumeEach
                }

                val command = jsonSerializer.decodeFromString<Command>(frame.readText())
                if (!eventStream.processCommand(command, volunteerId = principal.volunteer.id!!)) {
                    send("""{"error": "command failed"}""")
                }
            }
        } catch (_: ClosedReceiveChannelException) {
        } catch (exc: IOException) {
            logger.info { "WebSocket of ${principal.volunteer.login} closed: ${exc.message}" }
            cancel()
        } catch (exc: SerializationException) {
            logger.warning { "Bad command from ${principal.volunteer.login}: ${exc.message}" }
        } finally {
            outgoingStream.cancel()
        }
    }
}

private val AUTH_TIMEOUT = 10.seconds
private val logger by getLogger()
private val jsonSerializer = Json { encodeDefaults = true }
