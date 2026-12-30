package no.nav.emottak.ebms.validation

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import no.nav.emottak.ebms.CpaRepoClient
import no.nav.emottak.ebms.model.validateSignature
import no.nav.emottak.message.exception.CpaNotFoundException
import no.nav.emottak.message.exception.EbmsException
import no.nav.emottak.message.exception.isCpaNotFoundException
import no.nav.emottak.message.model.Direction
import no.nav.emottak.message.model.Direction.IN
import no.nav.emottak.message.model.Direction.OUT
import no.nav.emottak.message.model.EbmsMessage
import no.nav.emottak.message.model.ErrorCode
import no.nav.emottak.message.model.Feil
import no.nav.emottak.message.model.MessagingCharacteristicsRequest
import no.nav.emottak.message.model.MessagingCharacteristicsResponse
import no.nav.emottak.message.model.ValidationRequest
import no.nav.emottak.message.model.ValidationResult
import org.slf4j.LoggerFactory
import java.time.Clock

val log = LoggerFactory.getLogger("no.nav.emottak.ebms.validation.CPAValidationService")

open class CPAValidationService(
    val httpClient: CpaRepoClient,
    private val clock: Clock = Clock.systemUTC()
) {

    suspend fun validateIncomingMessage(message: EbmsMessage, checkSignature: Boolean = true): ValidationResult =
        getValidationResult(IN, message).also {
            validateResult(
                validationResult = it,
                message = message,
                checkSignature = checkSignature
            )
        }

    suspend fun validateOutgoingMessage(message: EbmsMessage): ValidationResult =
        getValidationResult(OUT, message).also {
            validateResult(
                validationResult = it,
                message = message,
                checkSignature = false
            )
        }

    suspend fun getMessageCharacteristicsType(message: EbmsMessage): MessagingCharacteristicsResponse = withContext(Dispatchers.IO) {
        httpClient.getMessagingCharacteristics(
            request = MessagingCharacteristicsRequest(
                requestId = message.requestId,
                cpaId = message.cpaId,
                partyIds = message.addressing.from.partyId,
                role = message.addressing.from.role,
                service = message.addressing.service,
                action = message.addressing.action
            )
        )
    }.also {
        log.debug(
            "Message characteristics strategy for message {}: duplicateElimination={}, ackRequested={}, ackSignatureRequested={}",
            message.requestId,
            it.duplicateElimination,
            it.ackRequested,
            it.ackSignatureRequested
        )
    }

    suspend fun getValidationResult(direction: Direction, message: EbmsMessage): ValidationResult {
        val validationRequest = ValidationRequest(
            direction,
            message.messageId,
            message.conversationId,
            message.cpaId,
            message.addressing,
            message.refToMessageId
        )
        val validationResult = withContext(Dispatchers.IO) {
            httpClient.postValidate(message.requestId, validationRequest)
        }
        return validationResult
    }

    open fun validateResult(validationResult: ValidationResult, message: EbmsMessage, checkSignature: Boolean): ValidationResult {
        if (!validationResult.valid()) {
            if (validationResult.isCpaNotFoundException()) throw CpaNotFoundException(validationResult)
            throw EbmsException(validationResult.error!!)
        }
        if (checkSignature) {
            try {
                message.validateSignature(validationResult.payloadProcessing!!.signingCertificate, clock)
            } catch (e: EbmsException) {
                throw e
            } catch (e: Exception) {
                throw EbmsException(
                    (validationResult.error ?: listOf()) + listOf(
                        Feil(
                            ErrorCode.SECURITY_FAILURE,
                            "Signeringsfeil: ${e.message}"
                        )
                    ),
                    e
                )
            }
        }
        return validationResult
    }
}
