package no.nav.emottak.ebms.async

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.html.respondHtml
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import no.nav.emottak.ebms.StatusResponse
import no.nav.emottak.ebms.async.configuration.config
import no.nav.emottak.ebms.async.kafka.consumer.REASON_FORCED_RETRY
import no.nav.emottak.ebms.async.kafka.consumer.getRecord
import no.nav.emottak.ebms.async.kafka.consumer.repeatRecord
import no.nav.emottak.ebms.async.leadership.BackgroundJobUnavailable
import no.nav.emottak.ebms.async.leadership.Leadership
import no.nav.emottak.ebms.async.model.SkipRetryResponseDto
import no.nav.emottak.ebms.async.persistence.repository.MessagePendingAckRepository
import no.nav.emottak.ebms.async.persistence.repository.PayloadRepository
import no.nav.emottak.ebms.async.persistence.repository.SkipRetryRepository
import no.nav.emottak.ebms.async.processing.MessageFilterService
import no.nav.emottak.ebms.async.processing.PayloadMessageService
import no.nav.emottak.ebms.async.processing.RetryService
import no.nav.emottak.ebms.async.util.EventRegistrationService
import no.nav.emottak.utils.kafka.model.EventType
import no.nav.emottak.utils.serialization.toEventDataJson
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import kotlin.uuid.Uuid

private const val REFERENCE_ID = "referenceId"
private const val RETRY_LIMIT = "retryLimit"
private const val KAFKA_OFFSET = "offset"
private const val MESSAGE_ID = "messageId"

@Serializable
data class LeaderStatus(val pod: String, val leader: String?, val isLeader: Boolean)

fun Routing.leaderStatus(leadership: Leadership): Route = get("/internal/leader") {
    val leader = leadership.leader.value
    call.response.header(HttpHeaders.CacheControl, "no-store")
    call.respond(
        if (leader == null) HttpStatusCode.ServiceUnavailable else HttpStatusCode.OK,
        LeaderStatus(leadership.podName, leader, leader == leadership.podName)
    )
}

fun Route.getPayloads(
    payloadRepository: PayloadRepository,
    eventRegistrationService: EventRegistrationService
): Route = get("/api/payloads/{$REFERENCE_ID}") {
    // TODO: Fjern kommentering når roller i yaml-filene har blitt rullet ut i dev og prod:
    // if (!call.isInApplicationRole(PAYLOAD_READ_ROLE)) return@get

    var referenceIdParameter: String? = null
    val referenceId: Uuid?
    // Validation
    try {
        referenceIdParameter = call.parameters[REFERENCE_ID]
        referenceId = Uuid.parse(referenceIdParameter!!)
    } catch (iae: IllegalArgumentException) {
        log.error("Invalid reference ID $referenceIdParameter has been sent", iae)
        call.respond(
            HttpStatusCode.BadRequest,
            iae.getErrorMessage()
        )
        return@get
    } catch (ex: Exception) {
        log.error("Exception occurred while validation of async payload request")
        call.respond(
            HttpStatusCode.BadRequest,
            ex.getErrorMessage()
        )
        return@get
    }

    // Sending response
    try {
        val listOfPayloads = payloadRepository.getByReferenceId(referenceId)

        if (listOfPayloads.isEmpty()) {
            call.respond(HttpStatusCode.NotFound, "Payload not found for reference ID $referenceId")

            eventRegistrationService.registerEvent(
                EventType.ERROR_WHILE_READING_PAYLOAD_FROM_DATABASE,
                requestId = referenceId,
                eventData = Exception("Payload not found for reference ID $referenceId").toEventDataJson()
                // conversationId ikke tilgjengelig
            )
        } else {
            call.respond(HttpStatusCode.OK, listOfPayloads)

            listOfPayloads.forEach {
                eventRegistrationService.registerEvent(
                    EventType.PAYLOAD_READ_FROM_DATABASE,
                    it
                    // conversationId ikke tilgjengelig
                )
            }
        }
    } catch (ex: Exception) {
        log.error("Exception occurred while retrieving Payload: ${ex.localizedMessage} (${ex::class.qualifiedName})")
        call.respond(
            HttpStatusCode.InternalServerError,
            ex.getErrorMessage()
        )

        eventRegistrationService.registerEvent(
            EventType.ERROR_WHILE_READING_PAYLOAD_FROM_DATABASE,
            requestId = referenceId,
            eventData = ex.toEventDataJson()
            // conversationId ikke tilgjengelig
        )
    }
    return@get
}

fun Route.getMessagesPendingAck(
    messagePendingAckRepository: MessagePendingAckRepository
): Route = get("/api/messages/pending-ack") {
    val since = parseSinceParameter(call.request.queryParameters["since"])
    call.respond(HttpStatusCode.OK, messagePendingAckRepository.findAllWithoutAck(since))
}

fun Route.getMessagesPendingAckHtml(
    messagePendingAckRepository: MessagePendingAckRepository
): Route = get("/api/messages/pending-ack/view") {
    val since = parseSinceParameter(call.request.queryParameters["since"])
    call.respondHtml(HttpStatusCode.OK) {
        renderMessagesPendingAck(messagePendingAckRepository.findAllWithoutAck(since))
    }
}

private fun parseSinceParameter(value: String?): Instant =
    if (value != null) {
        LocalDate.parse(value).atStartOfDay().toInstant(ZoneOffset.UTC)
    } else {
        Instant.now().minus(14, ChronoUnit.DAYS)
    }

fun Route.unacknowledge(
    messagePendingAckRepository: MessagePendingAckRepository
): Route =
    get("/api/unacknowledge/{$MESSAGE_ID}") {
        val messageIdParam = call.parameters[MESSAGE_ID]
        if (messageIdParam.isNullOrBlank()) {
            call.respondText(status = HttpStatusCode.BadRequest, text = "Must specify message ID.")
            return@get
        }
        val updated = messagePendingAckRepository.unregisterAckForMessage(messageIdParam)
        if (updated) {
            log.info("Unacknowledged message $messageIdParam")
            call.respondText(
                status = HttpStatusCode.OK,
                text = "Acknowledgement for message $messageIdParam has been unset. Message will be resent."
            )
        } else {
            call.respondText(
                status = HttpStatusCode.NotFound,
                text = "No message found with ID $messageIdParam"
            )
        }
    }

fun Routing.retryErrorsIncoming(
    retryService: RetryService,
    messageFilterService: MessageFilterService
): Route =
    get("/api/retry/incoming/limit/{$RETRY_LIMIT}") {
        if (!config().kafkaErrorQueue.active) {
            call.respondText(status = HttpStatusCode.ServiceUnavailable, text = "Incoming retry not active.")
            return@get
        }
        val limit = call.retryBatchLimit() ?: return@get
        try {
            retryService.consumeRetryQueueIncoming(limit, messageFilterService::filterMessage)
        } catch (e: BackgroundJobUnavailable) {
            call.respondText(e.message.orEmpty(), status = HttpStatusCode.ServiceUnavailable)
            return@get
        }
        call.respondText(
            status = HttpStatusCode.OK,
            text = "Incoming retry processing started with limit ${call.parameters[RETRY_LIMIT] ?: "default"}"
        )
    }

fun Routing.retryErrorsOutgoing(
    retryService: RetryService,
    payloadMessageService: PayloadMessageService
): Route =
    get("/api/retry/outgoing/limit/{$RETRY_LIMIT}") {
        if (!config().kafkaErrorQueueOut.active) {
            call.respondText(status = HttpStatusCode.ServiceUnavailable, text = "Outgoing retry not active.")
            return@get
        }
        val limit = call.retryBatchLimit() ?: return@get
        try {
            retryService.consumeRetryQueueOutgoing(limit, makeOutRetryProcessor(payloadMessageService))
        } catch (e: BackgroundJobUnavailable) {
            call.respondText(e.message.orEmpty(), status = HttpStatusCode.ServiceUnavailable)
            return@get
        }
        call.respondText(
            status = HttpStatusCode.OK,
            text = "Outgoing retry processing started with limit ${call.parameters[RETRY_LIMIT] ?: "default"}"
        )
    }

private suspend fun io.ktor.server.application.ApplicationCall.retryBatchLimit(): Int? {
    response.header(HttpHeaders.CacheControl, "no-store")
    val limit = parameters[RETRY_LIMIT]?.toIntOrNull()
    if (limit == null || limit <= 0) {
        respondText("Retry limit must be a positive integer.", status = HttpStatusCode.BadRequest)
        return null
    }
    return limit
}

fun Routing.rerunIncoming(
    retryService: RetryService,
    messageFilterService: MessageFilterService
): Route =
    get("/api/retry/incoming/rerun/offset/{$KAFKA_OFFSET}") {
        if (!config().kafkaErrorQueue.active) {
            call.respondText(status = HttpStatusCode.ServiceUnavailable, text = "Retry queue not active.")
            return@get
        }
        val offsetParam = (call.parameters[KAFKA_OFFSET])?.toLong()
        if (offsetParam == null) {
            call.respondText(status = HttpStatusCode.BadRequest, text = "Must specify offset of message to rerun.")
            return@get
        }
        retryService.forceRetryFailedIncomingMessage(
            offset = offsetParam,
            processor = messageFilterService::filterMessage
        )
        call.respondText(
            status = HttpStatusCode.OK,
            text = "Message with offset ${call.parameters[KAFKA_OFFSET]} has been re-run"
        )
    }

fun Routing.rerunOutgoing(
    retryService: RetryService,
    payloadMessageService: PayloadMessageService
): Route =
    get("/api/retry/outgoing/rerun/offset/{$KAFKA_OFFSET}") {
        if (!config().kafkaErrorQueueOut.active) {
            call.respondText(status = HttpStatusCode.ServiceUnavailable, text = "Outgoing retry queue not active.")
            return@get
        }
        val offsetParam = (call.parameters[KAFKA_OFFSET])?.toLong()
        if (offsetParam == null) {
            call.respondText(status = HttpStatusCode.BadRequest, text = "Must specify offset of message to rerun.")
            return@get
        }
        retryService.forceRetryFailedOutgoingMessage(
            offset = offsetParam,
            processor = makeOutRetryProcessor(payloadMessageService)
        )
        call.respondText(
            status = HttpStatusCode.OK,
            text = "Message with offset ${call.parameters[KAFKA_OFFSET]} has been re-run"
        )
    }

fun Routing.rerunOutgoingInterval(
    retryService: RetryService,
    payloadMessageService: PayloadMessageService
): Route =
    get("/api/retry/outgoing/rerun/interval/") {
        if (!config().kafkaErrorQueueOut.active) {
            call.respondText(status = HttpStatusCode.ServiceUnavailable, text = "Outgoing retry queue not active.")
            return@get
        }
        val startOffset = call.request.queryParameters["start"]?.toInt() ?: 0
        val endOffset = call.request.queryParameters["end"]?.toInt() ?: (Int.MAX_VALUE - 1)

        call.respondText(
            status = HttpStatusCode.OK,
            text = "Rerunning outgoing messages (StartingOffset=$startOffset, EndOffset=$endOffset)"
        )
        retryService.rerunUniqueKeysOutgoing(makeOutRetryProcessor(payloadMessageService), startOffset, endOffset)
    }

fun Route.redeliverToSendIn() {
    get("/api/redeliver/offset/{$KAFKA_OFFSET}") {
        repeatRecord(call.parameters[KAFKA_OFFSET]!!, config().kafkaEbmsInPayloadProducer.topic, config().kafka)
        call.respond(HttpStatusCode.OK)
    }
}

fun Route.forceRetryMessageIn(
    retryService: RetryService
): Route =
    get("/api/retry/incoming/force/offset/{$KAFKA_OFFSET}") {
        if (!config().kafkaErrorQueue.active) {
            call.respondText(status = HttpStatusCode.ServiceUnavailable, text = "Incoming retry queue not active.")
            return@get
        }
        withContext(Dispatchers.IO) {
            val record = getRecord(
                config().kafkaPayloadReceiver.topic,
                config().kafka.copy(groupId = "ebms-provider-retry"),
                (call.parameters[KAFKA_OFFSET])?.toLong() ?: 0
            )
            retryService.failedMessageKafkaHandler.sendToRetryQueueIncoming(
                record = record ?: throw Exception("No Record found. Offset: ${call.parameters[KAFKA_OFFSET]}"),
                reason = REASON_FORCED_RETRY
            )
            call.respondText(
                status = HttpStatusCode.OK,
                text = "Payload message with offset ${call.parameters[KAFKA_OFFSET]} and key ${record.key()} has been added to incoming retry queue"
            )
        }
    }

fun Route.forceRetryMessageOut(
    retryService: RetryService
): Route =
    get("/api/retry/outgoing/force/offset/{$KAFKA_OFFSET}") {
        if (!config().kafkaErrorQueueOut.active) {
            call.respondText(status = HttpStatusCode.ServiceUnavailable, text = "Outgoing retry queue not active.")
            return@get
        }
        CoroutineScope(Dispatchers.IO).launch() {
            val record = getRecord(
                config().kafkaEbmsOutPayloadReceiver.topic,
                config().kafka.copy(groupId = "ebms-provider-retry-out"),
                (call.parameters[KAFKA_OFFSET])?.toLong() ?: 0
            )
            retryService.failedMessageKafkaHandler.sendToRetryQueueOutgoing(
                record = record ?: throw Exception("No Record found. Offset: ${call.parameters[KAFKA_OFFSET]}"),
                reason = REASON_FORCED_RETRY
            )
            call.respondText(
                status = HttpStatusCode.OK,
                text = "Payload message with offset ${call.parameters[KAFKA_OFFSET]} has been added to outgoing retry queue"
            )
        }.join()
    }

fun Route.pauseRetries(
    pauseRetryErrorsTimerFlag: PauseRetryErrorsTimerFlag,
    leadership: Leadership
): Route =
    get("/api/pauseretry") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        if (!leadership.isLeader) {
            call.respond(HttpStatusCode.ServiceUnavailable, StatusResponse("Not leader"))
            return@get
        }
        pauseRetryErrorsTimerFlag.paused = true
        log.info("Pausing retry task.")
        call.respond(StatusResponse("Error retries are PAUSED"))
    }

fun Route.resumeRetries(
    pauseRetryErrorsTimerFlag: PauseRetryErrorsTimerFlag,
    leadership: Leadership
): Route =
    get("/api/resumeretry") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        if (!leadership.isLeader) {
            call.respond(HttpStatusCode.ServiceUnavailable, StatusResponse("Not leader"))
            return@get
        }
        pauseRetryErrorsTimerFlag.paused = false
        log.info("Resuming retry task.")
        call.respond(StatusResponse("Error retries are RESUMED"))
    }

fun Route.skipRetryMessages(
    skipRetryRepository: SkipRetryRepository
): Route =
    post("/api/retry/skip") {
        // TODO: Fjern kommentering når roller i yaml-filene har blitt rullet ut i dev og prod:
        // if (!call.isInApplicationRole(RETRY_SKIP_ROLE)) return@post

        val requestIds: List<String> = call.receive<List<String>>()
        if (requestIds.isEmpty()) {
            call.respondText(status = HttpStatusCode.BadRequest, text = "No requestIds in post data")
            return@post
        }
        log.info("Requesting skipping of following requestIds: $requestIds")
        val invalidIds = mutableListOf<String>()
        val alreadySkippingIds = mutableListOf<String>()
        for (requestId in requestIds) {
            try {
                if (!skipRetryRepository.insert(requestId)) alreadySkippingIds.add(requestId)
            } catch (_: IllegalArgumentException) {
                invalidIds.add(requestId)
            }
        }
        log.info("Skipping of requestIds saved to DB (invalidIds: ${invalidIds.size}, alreadySkippingIds: ${alreadySkippingIds.size})")
        call.respond(HttpStatusCode.OK, SkipRetryResponseDto(invalidIds, alreadySkippingIds))
    }

fun Route.getSkipRetryIds(
    skipRetryRepository: SkipRetryRepository
): Route =
    get("/api/retry/skip") {
        // TODO: Fjern kommentering når roller i yaml-filene har blitt rullet ut i dev og prod:
        // if (!call.isInApplicationRole(RETRY_SKIP_ROLE)) return@post
        log.info("Requesting all requestIds from skip_retry-table")
        val requestIds = skipRetryRepository.getAll()
        call.respond(HttpStatusCode.OK, requestIds)
    }

private fun Exception.getErrorMessage(): String {
    return localizedMessage ?: cause?.message ?: javaClass.simpleName
}
