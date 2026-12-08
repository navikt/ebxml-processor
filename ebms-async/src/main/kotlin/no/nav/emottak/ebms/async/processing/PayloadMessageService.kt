package no.nav.emottak.ebms.async.processing

import io.github.nomisRev.kafka.receiver.ReceiverRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import no.nav.emottak.ebms.async.kafka.consumer.retryCount
import no.nav.emottak.ebms.async.kafka.producer.EbmsMessageProducer
import no.nav.emottak.ebms.async.log
import no.nav.emottak.ebms.async.persistence.repository.MessagePendingAckRepository
import no.nav.emottak.ebms.async.persistence.repository.MessageReceivedRepository
import no.nav.emottak.ebms.async.util.EventRegistrationService
import no.nav.emottak.ebms.model.signer
import no.nav.emottak.ebms.processing.ProcessingService
import no.nav.emottak.ebms.validation.CPAValidationService
import no.nav.emottak.message.exception.CertificateValidationException
import no.nav.emottak.message.exception.EbmsException
import no.nav.emottak.message.exception.SignatureValidationException
import no.nav.emottak.message.exception.UNSUPPORTED_SERVICES
import no.nav.emottak.message.exception.UnsupportedServiceException
import no.nav.emottak.message.model.Direction
import no.nav.emottak.message.model.PayloadMessage
import no.nav.emottak.message.model.ValidationResult
import no.nav.emottak.util.createX509Certificate
import no.nav.emottak.util.marker
import no.nav.emottak.utils.common.model.Addressing
import no.nav.emottak.utils.common.model.Party
import no.nav.emottak.utils.common.model.PartyId
import org.oasis_open.committees.ebxml_cppa.schema.cpp_cpa_2_0.PerMessageCharacteristicsType

class PayloadMessageService(
    val cpaValidationService: CPAValidationService,
    val processingService: ProcessingService,
    val ebmsSignalProducer: EbmsMessageProducer,
    val payloadMessageForwardingService: PayloadMessageForwardingService,
    val eventRegistrationService: EventRegistrationService,
    val messageReceivedRepository: MessageReceivedRepository,
    val retryService: RetryService,
    val messagePendingAckRepository: MessagePendingAckRepository
) {
    private val messageLocks = MessageProcessingLocks()

    suspend fun process(
        record: ReceiverRecord<String, ByteArray>,
        ebmsPayloadMessage: PayloadMessage,
        forceSkipDuplicateCheck: Boolean = false
    ) = messageLocks.withLock(listOf("incoming", ebmsPayloadMessage.cpaId, ebmsPayloadMessage.conversationId, ebmsPayloadMessage.messageId)) {
        processIncoming(record, ebmsPayloadMessage, forceSkipDuplicateCheck)
    }

    private suspend fun processIncoming(
        record: ReceiverRecord<String, ByteArray>,
        ebmsPayloadMessage: PayloadMessage,
        forceSkipDuplicateCheck: Boolean
    ) {
        runCatching {
            if (forceSkipDuplicateCheck) {
                log.warn(
                    ebmsPayloadMessage.marker(),
                    "Skipping duplicate check. (forceSkipDuplicateCheck = true). Bypassing Acknowlegment."
                )
                processWithoutAcknow(record, ebmsPayloadMessage)
                return
            }
            if (isDuplicateMessage(ebmsPayloadMessage)) {
                log.info(
                    ebmsPayloadMessage.marker(),
                    "Got duplicate payload message with reference <${ebmsPayloadMessage.requestId}>"
                )
            } else {
                messageReceivedRepository.messageReceived(ebmsPayloadMessage)
                eventRegistrationService.registerEventMessageDetails(ebmsPayloadMessage)
                verifyServiceIsSupported(ebmsPayloadMessage)
                if (record.retryCount() > 0) {
                    eventRegistrationService.registerMessageRetried(ebmsPayloadMessage, record.retryCount())
                }
                processPayloadMessage(ebmsPayloadMessage)
            }
            messageReceivedRepository.messageAcknowledged(ebmsPayloadMessage)
            returnAcknowledgment(ebmsPayloadMessage)
        }.onFailure { exception ->
            if (exception is CancellationException) throw exception
            currentCoroutineContext().ensureActive()
            when (exception) {
                is UnsupportedServiceException -> handleUnsupportedServiceException(ebmsPayloadMessage, exception)
                is EbmsException -> handleEbmsException(ebmsPayloadMessage, exception)
                else -> handleUnexpectedException(ebmsPayloadMessage, exception)
            }
            retryService.incomingRetryEval(record = record, payloadMessage = ebmsPayloadMessage, exception = exception)
        }
    }

    private suspend fun processWithoutAcknow(
        record: ReceiverRecord<String, ByteArray>,
        ebmsPayloadMessage: PayloadMessage
    ) {
        runCatching {
            eventRegistrationService.registerEventMessageDetails(ebmsPayloadMessage)
            verifyServiceIsSupported(ebmsPayloadMessage)
            if (record.retryCount() > 0) {
                eventRegistrationService.registerMessageRetried(ebmsPayloadMessage, record.retryCount())
            }
            processPayloadMessage(ebmsPayloadMessage)
        }.onFailure { exception ->
            if (exception is CancellationException) throw exception
            currentCoroutineContext().ensureActive()
            when (exception) {
                is UnsupportedServiceException -> handleUnsupportedServiceException(ebmsPayloadMessage, exception)
                is EbmsException -> handleEbmsException(ebmsPayloadMessage, exception)
                else -> handleUnexpectedException(ebmsPayloadMessage, exception)
            }
            log.warn(ebmsPayloadMessage.marker(), "ErrorSignal will not be sent. Message will not be retried.")
        }
    }

    private fun verifyServiceIsSupported(ebmsPayloadMessage: PayloadMessage) {
        if (UNSUPPORTED_SERVICES.containsKey(ebmsPayloadMessage.addressing.service)) {
            throw UnsupportedServiceException(UNSUPPORTED_SERVICES[ebmsPayloadMessage.addressing.service]!!)
        }
    }

    private suspend fun handleUnsupportedServiceException(
        ebmsPayloadMessage: PayloadMessage,
        exception: EbmsException
    ) {
        eventRegistrationService.registerMessageCompleted(
            ebmsPayloadMessage,
            eventData = "{\"unsupported_service\": \"${exception.message}\"}"
        )
        log.warn(ebmsPayloadMessage.marker(), exception.message)
    }

    private suspend fun handleEbmsException(ebmsPayloadMessage: PayloadMessage, exception: EbmsException) {
        when (exception) {
            is SignatureValidationException -> eventRegistrationService.registerSignatureValidationFailed(
                ebmsPayloadMessage,
                exception
            )

            is CertificateValidationException -> eventRegistrationService.registerCertificateValidationFailed(
                ebmsPayloadMessage,
                exception
            )

            else -> eventRegistrationService.registerUnknownError(ebmsPayloadMessage, exception)
        }
        log.error(ebmsPayloadMessage.marker(), exception.message ?: "Message processing ebms error", exception)
    }

    private suspend fun handleUnexpectedException(ebmsPayloadMessage: PayloadMessage, exception: Throwable) {
        eventRegistrationService.registerUnknownError(ebmsPayloadMessage, exception)
        log.error(ebmsPayloadMessage.marker(), exception.message ?: "Message processing error", exception)
    }

    suspend fun processOutboundResponse(
        record: ReceiverRecord<String, ByteArray>,
        ebmsPayloadMessage: PayloadMessage
    ) = messageLocks.withLock(listOf("outgoing", ebmsPayloadMessage.messageId)) {
        processOutgoing(record, ebmsPayloadMessage)
    }

    private suspend fun processOutgoing(
        record: ReceiverRecord<String, ByteArray>,
        ebmsPayloadMessage: PayloadMessage
    ) {
        runCatching {
            log.info(
                ebmsPayloadMessage.marker(),
                "Got outbound response message from ebms.out.payload with reference <${ebmsPayloadMessage.requestId}>"
            )
            if (messagePendingAckRepository.existsForMessageId(ebmsPayloadMessage.messageId)) {
                log.info(
                    ebmsPayloadMessage.marker(),
                    "Outgoing message ${ebmsPayloadMessage.messageId} has already been processed successfully, skipping"
                )
                return@runCatching
            }

            // Spesialbehandling av responser for sykmelding/legemelding, inneholder antagelig for lite info til å kunne sendes ut
            if (ebmsPayloadMessage.addressing.service == "Sykmelding" || ebmsPayloadMessage.addressing.service == "Legemelding") {
                returnEnrichedMessage(ebmsPayloadMessage)
                return@runCatching
            }
            payloadMessageForwardingService.returnMessageResponse(ebmsPayloadMessage)
        }.onFailure { exception ->
            if (exception is CancellationException) throw exception
            currentCoroutineContext().ensureActive()
            log.error(ebmsPayloadMessage.marker(), exception.message ?: "Outbound response processing error", exception)
            retryService.outgoingRetryEval(record = record, payloadMessage = ebmsPayloadMessage, exception = exception)
        }
    }

    private suspend fun returnEnrichedMessage(ebmsPayloadMessage: PayloadMessage) {
        log.debug(
            ebmsPayloadMessage.marker(),
            "Looking up incoming data for outbound response ${ebmsPayloadMessage.addressing.service} message ${ebmsPayloadMessage.messageId}, ref to ${ebmsPayloadMessage.refToMessageId}"
        )
        val incomingMessage = messageReceivedRepository.getByMessageId(ebmsPayloadMessage.refToMessageId!!)
        if (incomingMessage == null) {
            log.warn(
                ebmsPayloadMessage.marker(),
                "Could not find incoming message with message id ${ebmsPayloadMessage.refToMessageId}"
            )
            payloadMessageForwardingService.returnMessageResponse(ebmsPayloadMessage)
        } else {
            log.debug(
                ebmsPayloadMessage.marker(),
                "Found incoming message with message id {}: {}",
                ebmsPayloadMessage.refToMessageId,
                incomingMessage
            )
            val incomingPartyIdType =
                incomingMessage.senderId.takeIf { it.length == 9 }?.let { "ENH" } ?: "HER" // Litt hacky men i praksis vil ikke HERID ha 9 sifer selv om de kan
            val toParty = Party(
                listOf(
                    PartyId(
                        incomingPartyIdType,
                        incomingMessage.senderId
                    )
                ),
                incomingMessage.senderRole
            )

            val addressing = Addressing(
                toParty,
                ebmsPayloadMessage.addressing.from,
                ebmsPayloadMessage.addressing.service,
                ebmsPayloadMessage.addressing.action
            )
            val enrichedMessage = ebmsPayloadMessage.copy(
                conversationId = incomingMessage.conversationId,
                cpaId = incomingMessage.cpaId,
                addressing = addressing
            )
            log.info(
                enrichedMessage.marker(),
                "Enriched outgoing payload: Message ID: ${enrichedMessage.messageId}, Service: ${enrichedMessage.addressing.service}, " +
                    "Refto Message ID: ${enrichedMessage.refToMessageId}, Role: ${enrichedMessage.addressing.from.role}, " +
                    "Action: ${enrichedMessage.addressing.action}, From: ${enrichedMessage.addressing.from.partyId}, " +
                    "Conversation ID (from inbound): ${enrichedMessage.conversationId}, CPA ID (from inbound): ${enrichedMessage.cpaId}, " +
                    "To-role (from inbound): ${enrichedMessage.addressing.to.role}, To (from inbound): ${enrichedMessage.addressing.to.partyId}"
            )
            payloadMessageForwardingService.returnMessageResponse(enrichedMessage)
        }
    }

    private suspend fun processPayloadMessage(ebmsPayloadMessage: PayloadMessage) {
        log.info(ebmsPayloadMessage.marker(), "Got payload message with reference <${ebmsPayloadMessage.requestId}>")
        val validationResult = cpaValidationService.validateIncomingMessage(ebmsPayloadMessage, true)
        eventRegistrationService.registerSignatureValidated(
            ebmsPayloadMessage,
            createX509Certificate(validationResult.payloadProcessing!!.signingCertificate.certificate)
        )
        val (processedPayload, direction) = processingService.processAsync(
            ebmsPayloadMessage,
            validationResult.payloadProcessing
        )
        when (direction) {
            Direction.IN -> {
                routeDependingOnMessageType(processedPayload, validationResult)
            }

            Direction.OUT -> payloadMessageForwardingService.returnMessageResponse(processedPayload)
        }
    }

    private suspend fun routeDependingOnMessageType(
        processedPayload: PayloadMessage,
        validationResult: ValidationResult
    ) {
        when (val messageType = messageTypeByServiceName(processedPayload.addressing.service)) {
            MessageType.HAR_BORGER_FRIKORT_MENGDE, MessageType.INNTEKTSFORESPORSEL -> {
                log.info(processedPayload.marker(), "Calling SendIn SYNCHRONOUSLY for $messageType")
                payloadMessageForwardingService.forwardMessageWithSyncResponse(processedPayload)
            }

            MessageType.TREKKOPPLYSNING, MessageType.SYKMELDING, MessageType.LEGEMELDING -> {
                log.info(processedPayload.marker(), "Calling SendIn ASYNCHRONOUSLY via HTTP for $messageType")
                payloadMessageForwardingService.forwardMessageWithAsyncResponse(
                    processedPayload,
                    validationResult.partnerId
                )
            }

            MessageType.BEHANDLERKRAV, MessageType.OPPGJORSKONTROLL,
            MessageType.DIALOGMOTE_INNKALLING, MessageType.FORESPORSEL_FRA_SAKSBEHANDLER, MessageType.HENVENDELSE_FRA_LEGE,
            MessageType.HENVENDELSE_FRA_SAKSBEHANDLER, MessageType.OPPFOLGINGSPLAN -> {
                log.info(processedPayload.marker(), "Calling SendIn ASYNCHRONOUSLY via Kafka for $messageType")
                payloadMessageForwardingService.forwardMessageWithAsyncResponseKafka(
                    processedPayload,
                    validationResult.partnerId
                )
            }

            else -> {
                log.warn(processedPayload.marker(), "Skipping SendIn for ${processedPayload.addressing.service}")
            }
        }
    }

    private suspend fun returnAcknowledgment(ebmsPayloadMessage: PayloadMessage) {
        val acknowledgment = ebmsPayloadMessage.createAcknowledgment().also {
            eventRegistrationService.registerEventMessageDetails(it)
        }
        val validationResult = cpaValidationService.validateOutgoingMessage(acknowledgment)
        sendSignalResponseToTopic(
            ebmsSignalProducer,
            eventRegistrationService,
            acknowledgment.toEbmsDokument().signer(validationResult.payloadProcessing!!.signingCertificate),
            validationResult.signalEmailAddress
        )
        log.info(acknowledgment.marker(), "Acknowledgment returned")
    }

    suspend fun isDuplicateMessage(ebmsPayloadMessage: PayloadMessage): Boolean {
        val duplicateEliminationStrategy = try {
            cpaValidationService.getMessageCharacteristicsType(ebmsPayloadMessage).duplicateElimination
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            currentCoroutineContext().ensureActive()
            log.warn(ebmsPayloadMessage.marker(), "Error checking duplicate status", e)
            null
        }

        return when (duplicateEliminationStrategy) {
            PerMessageCharacteristicsType.ALWAYS -> {
                messageReceivedRepository.isAcknowledged(ebmsPayloadMessage)
            }

            PerMessageCharacteristicsType.PER_MESSAGE -> {
                ebmsPayloadMessage.duplicateElimination && messageReceivedRepository.isAcknowledged(ebmsPayloadMessage)
            }

            PerMessageCharacteristicsType.NEVER -> false
            null -> false
        }
    }
}
