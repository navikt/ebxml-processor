package no.nav.emottak.ebms.async.processing

import kotlinx.serialization.json.Json
import no.nav.emottak.ebms.async.log
import no.nav.emottak.ebms.async.persistence.repository.MessagePendingAckRepository
import no.nav.emottak.ebms.async.util.EventRegistrationService
import no.nav.emottak.ebms.validation.CPAValidationService
import no.nav.emottak.message.exception.CpaNotFoundException
import no.nav.emottak.message.exception.EbmsException
import no.nav.emottak.message.model.Acknowledgment
import no.nav.emottak.message.model.EbmsMessage
import no.nav.emottak.message.model.MessageError
import no.nav.emottak.util.marker
import no.nav.emottak.utils.common.parseOrGenerateUuid
import no.nav.emottak.utils.kafka.model.EventDataType
import no.nav.emottak.utils.kafka.model.EventType

class SignalMessageService(
    val cpaValidationService: CPAValidationService,
    val eventRegistrationService: EventRegistrationService,
    val messagePendingAckRepository: MessagePendingAckRepository
) {

    suspend fun processSignal(requestId: String, ebxmlSignalMessage: EbmsMessage) {
        try {
            when (ebxmlSignalMessage) {
                is Acknowledgment -> processAcknowledgment(ebxmlSignalMessage)
                is MessageError -> processMessageError(ebxmlSignalMessage)
                else -> {
                    log.warn(ebxmlSignalMessage.marker(), "Cannot process message as signal message: $requestId")
                    throw RuntimeException("Cannot process message as signal message: $requestId")
                }
            }
        } catch (e: EbmsException) {
            log.error("EbmsException processing signal requestId [$requestId]. Message: ${e.message}", e)
        } catch (e: Exception) {
            log.error("Unknown error processing signal requestId [$requestId]. Message: ${e.message}", e)
            throw e
        }
    }

    suspend fun processAcknowledgment(acknowledgment: Acknowledgment) {
        val checkSignature = messagePendingAckRepository.wasAckSignatureRequested(acknowledgment.refToMessageId)
        if (checkSignature == null) {
            log.info(acknowledgment.marker(), "No pending message found for messageId <${acknowledgment.refToMessageId}>")
            return
        }
        eventRegistrationService.registerEventMessageDetails(acknowledgment)
        validateIncomingSignal(
            message = acknowledgment,
            eventMessageId = acknowledgment.refToMessageId,
            checkSignature = checkSignature
        )
        eventRegistrationService.registerEvent(
            eventType = EventType.MESSAGEFLOW_COMPLETED,
            conversationId = acknowledgment.conversationId,
            messageId = acknowledgment.refToMessageId,
            requestId = acknowledgment.requestId.parseOrGenerateUuid()
        )
        log.info(acknowledgment.marker(), "Got acknowledgment with requestId <${acknowledgment.requestId}>")
        messagePendingAckRepository.registerAckForMessage(acknowledgment.refToMessageId)
    }

    suspend fun processMessageError(messageError: MessageError) {
        val refToMessageId = messageError.refToMessageId
        if (refToMessageId == null) {
            log.warn(messageError.marker(), "MessageError has no RefToMessageId; reporting errors for messageId <${messageError.messageId}>")
        } else if (!messagePendingAckRepository.existsForMessageId(refToMessageId)) {
            log.info(messageError.marker(), "No pending message found for messageId <$refToMessageId>")
            return
        }
        val eventMessageId = refToMessageId ?: messageError.messageId
        eventRegistrationService.registerEventMessageDetails(messageError)
        validateIncomingSignal(
            message = messageError,
            eventMessageId = eventMessageId,
            checkSignature = true
        )
        log.info(messageError.marker(), "Got MessageError with requestId <${messageError.requestId}>")
        messageError.feil.forEach { error ->
            log.warn(messageError.marker(), "Code: ${error.code}, Description: ${error.descriptionText}")
            eventRegistrationService.registerEvent(
                eventType = EventType.UNKNOWN_ERROR_OCCURRED,
                requestId = messageError.requestId.parseOrGenerateUuid(),
                messageId = eventMessageId,
                eventData = Json.encodeToString(
                    mapOf(
                        EventDataType.ERROR_MESSAGE to "${error.code}: ${error.descriptionText}"
                    )
                ),
                conversationId = messageError.conversationId
            )
        }
    }

    private suspend fun validateIncomingSignal(
        message: EbmsMessage,
        eventMessageId: String,
        checkSignature: Boolean
    ) {
        val validationResult = cpaValidationService.validateIncomingMessage(message, checkSignature = false)
        if (!checkSignature) return

        try {
            cpaValidationService.validateResult(
                validationResult = validationResult,
                message = message,
                checkSignature = true
            )
        } catch (e: EbmsException) {
            when (e) {
                is CpaNotFoundException ->
                    // CPA_NOT_FOUND_ERROR-event already registered in cpa-repo
                    log.warn(message.marker(), "CPA not found: ${e.message}")
                else -> {
                    log.warn(
                        message.marker(),
                        "Signature validation failed for signal with requestId <${message.requestId}>, " +
                            "continuing processing: ${e.message}",
                        e
                    )
                    eventRegistrationService.registerEvent(
                        eventType = EventType.SIGNATURE_CHECK_FAILED,
                        conversationId = message.conversationId,
                        messageId = eventMessageId,
                        requestId = message.requestId.parseOrGenerateUuid(),
                        eventData = Json.encodeToString(
                            mapOf(
                                EventDataType.ERROR_MESSAGE to "Signeringsfeil: ${e.message}"
                            )
                        )
                    )
                }
            }
        }
    }
}
