package no.nav.emottak.ebms.async.processing

import io.github.nomisRev.kafka.receiver.ReceiverRecord
import kotlinx.coroutines.CancellationException
import no.nav.emottak.ebms.async.configuration.ErrorRetryPolicy
import no.nav.emottak.ebms.async.configuration.config
import no.nav.emottak.ebms.async.incrementFirstFailure
import no.nav.emottak.ebms.async.kafka.consumer.FailedMessageKafkaHandler
import no.nav.emottak.ebms.async.kafka.consumer.asReceiverRecord
import no.nav.emottak.ebms.async.kafka.consumer.getRecords
import no.nav.emottak.ebms.async.kafka.consumer.getRetryIncomingRecord
import no.nav.emottak.ebms.async.kafka.consumer.getRetryOutgoingRecord
import no.nav.emottak.ebms.async.kafka.consumer.retryCount
import no.nav.emottak.ebms.async.kafka.consumer.retryCounter
import no.nav.emottak.ebms.async.log
import no.nav.emottak.ebms.async.persistence.repository.SkipRetryRepository
import no.nav.emottak.ebms.async.util.EventRegistrationService
import no.nav.emottak.ebms.async.util.withKafkaLoggingContext
import no.nav.emottak.ebms.model.signer
import no.nav.emottak.ebms.validation.CPAValidationService
import no.nav.emottak.message.exception.EbmsException
import no.nav.emottak.message.model.Direction
import no.nav.emottak.message.model.EbmsDocument
import no.nav.emottak.message.model.EbmsMessage
import no.nav.emottak.message.model.EmailAddress
import no.nav.emottak.message.model.ErrorCode
import no.nav.emottak.message.model.PayloadMessage
import no.nav.emottak.util.marker
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.oasis_open.committees.ebxml_cppa.schema.cpp_cpa_2_0.EndpointTypeType
import java.time.Instant
import java.time.LocalDateTime
import kotlin.time.toJavaDuration

// Special logging/warning after 10 retries, which normally means a message has been retried for 5 hours
const val RETRY_MANY_TIMES_LOGGING_THRESHOLD = 10

// Header set by the SMTP mottak (if the message arrived via email), used as a fallback recipient
// for an error signal when the CPA-ID cannot be resolved to a signal email address.
private const val SENDER_ADDRESS_HEADER = "senderAddress"

// Reason message when a message is skipped
const val SKIP_RETRY_MSG = "Skipping retry"

class RetryService(
    val cpaValidationService: CPAValidationService,
    val eventRegistrationService: EventRegistrationService,
    val failedMessageKafkaHandler: FailedMessageKafkaHandler,
    val skipRetryRepository: SkipRetryRepository,
    val signalSender: suspend (EbmsDocument, List<EmailAddress>) -> Unit
) {
    var skipRequestIds = skipRetryRepository.getAll()

    suspend fun rerunUniqueKeysOutgoing(
        processor: suspend (ReceiverRecord<String, ByteArray>) -> Unit,
        startOffset: Int = 0,
        endOffset: Int = Int.MAX_VALUE - 1
    ) {
        log.info("Starting rerun of all outgoing messages (StartingOffset=$startOffset, EndOffset=$endOffset).")

        val seenKeys = mutableSetOf<String>()
        var skippedDuplicates = 0
        var processed = 0
        var currentOffset = startOffset.toLong()

        while (currentOffset <= endOffset.toLong()) {
            val recordBatch = getRecords(
                config().kafkaErrorQueueOut.topic,
                config().kafka,
                fromOffset = currentOffset,
                requestedRecords = config().kafka.maxPollRecords
            ).filter { it.offset() <= endOffset.toLong() }

            if (recordBatch.isEmpty()) break

            recordBatch.forEach { record ->
                if (seenKeys.add(record.key())) {
                    withKafkaLoggingContext(record, isRetry = true) {
                        processor(record)
                    }
                    processed++
                } else {
                    skippedDuplicates++
                }
            }
            currentOffset = recordBatch.last().offset() + 1
        }

        log.info("Outgoing retry topic scan complete: $processed abandoned messages processed, $skippedDuplicates duplicates skipped")
    }

    internal suspend fun incomingRetryEval(
        record: ReceiverRecord<String, ByteArray>,
        payloadMessage: PayloadMessage,
        exception: Throwable,
        retryReason: String = exception.message ?: "Unknown error"
    ) {
        val retryCount = record.retryCount()
        val senderAddress = record.headers().lastHeader(SENDER_ADDRESS_HEADER)?.value()?.let { String(it) }
        val (decision, reason) = decideRetry(
            requestId = payloadMessage.requestId,
            ttl = payloadMessage.timeToLive,
            retriedAlready = retryCount,
            maxRetries = config().errorRetryPolicyIncoming.maxRetries,
            exception
        )
        when (decision) {
            RetryDecision.RETRY -> {
                if (retryCount == 0) {
                    failedMessageKafkaHandler.meterRegistry.incrementFirstFailure("incoming", payloadMessage.addressing.service, payloadMessage.addressing.action)
                }
                failedMessageKafkaHandler.sendToRetryQueueIncoming(record, retryReason, getNextRetryTime(record, config().errorRetryPolicyIncoming))
            }
            RetryDecision.TTL_EXPIRED -> {
                returnMessageErrorSafely(
                    payloadMessage,
                    EbmsException(
                        "TimeToLive expired",
                        errorCode = ErrorCode.TIME_TO_LIVE_EXPIRED,
                        cause = exception
                    ),
                    senderAddress
                )
                log.warn(payloadMessage.marker(), "MESSAGE_GIVEN_UP: TTL expired: incoming with key ${record.key()} at offset ${record.offset()}, retried $retryCount times", exception)
            }
            RetryDecision.MAX_RETRIES_EXCEEDED -> {
                returnMessageErrorSafely(
                    payloadMessage,
                    exception as? EbmsException
                        ?: EbmsException(
                            "Max Retries expired",
                            errorCode = ErrorCode.DELIVERY_FAILURE,
                            cause = exception
                        ),
                    senderAddress
                )
                log.warn(payloadMessage.marker(), "MESSAGE_GIVEN_UP: Max Retry Exceeded: incoming with key ${record.key()} at offset ${record.offset()}, retried $retryCount times", exception)
            }
            RetryDecision.NO_RETRY -> {
                if (reason == SKIP_RETRY_MSG) {
                    skipRetry(payloadMessage)
                }
                returnMessageErrorSafely(
                    payloadMessage,
                    exception as? EbmsException
                        ?: EbmsException(
                            "Unknown delivery failure",
                            errorCode = ErrorCode.DELIVERY_FAILURE,
                            cause = exception
                        ),
                    senderAddress
                )
                log.warn(payloadMessage.marker(), "MESSAGE_GIVEN_UP: No Retry: incoming with key ${record.key()} at offset ${record.offset()}", exception)
            }
        }
        log.info("Decision [$decision]:\n" + "Failing payload sent at ${payloadMessage.sentAt ?: "unknown"}, error type: ${exception::class.simpleName ?: "Unknown error"}, reason: $retryReason, retries already performed: $retryCount. Decision reason: $reason")
    }

    internal suspend fun outgoingRetryEval(
        record: ReceiverRecord<String, ByteArray>,
        payloadMessage: PayloadMessage,
        exception: Throwable,
        retryReason: String = exception.message ?: "Unknown error"
    ) {
        val retryCount = record.retryCount()
        val (decision, reason) = decideRetry(
            requestId = payloadMessage.requestId,
            ttl = payloadMessage.timeToLive,
            retriedAlready = retryCount,
            maxRetries = config().errorRetryPolicyOutgoing.maxRetries,
            exception
        )
        when (decision) {
            RetryDecision.RETRY -> {
                if (retryCount == 0) {
                    failedMessageKafkaHandler.meterRegistry.incrementFirstFailure("outgoing", payloadMessage.addressing.service, payloadMessage.addressing.action)
                }
                failedMessageKafkaHandler.sendToRetryQueueOutgoing(record, retryReason, getNextRetryTime(record, config().errorRetryPolicyOutgoing))
            }
            RetryDecision.TTL_EXPIRED -> log.error(payloadMessage.marker(), "MESSAGE_GIVEN_UP: outgoing with key ${record.key()} at offset ${record.offset()}, retried $retryCount times, ebXML TimeToLive expired", exception)
            RetryDecision.MAX_RETRIES_EXCEEDED -> log.error(payloadMessage.marker(), "MESSAGE_GIVEN_UP: outgoing with key ${record.key()} at offset ${record.offset()}, retried $retryCount times, ebXML Max Retries exhausted", exception)
            RetryDecision.NO_RETRY -> {
                if (reason == SKIP_RETRY_MSG) {
                    skipRetry(payloadMessage)
                }
                log.error(payloadMessage.marker(), "MESSAGE_GIVEN_UP: outgoing with key ${record.key()} at offset ${record.offset()}, no retry for this error", exception)
            }
        }
        log.info("Decision [$decision]:\n" + "Failing outgoing payload sent at ${payloadMessage.sentAt ?: "unknown"}, error type: ${exception::class.simpleName ?: "Unknown error"}, reason: $retryReason, retries already performed: $retryCount. Decision reason: $reason")
    }

    /**
     * Polls the incoming retry queue and processes each record.
     * Records that are ready to retry are handed to [processor].
     * Records not yet due are re-queued without advancing their retry time.
     *
     * @param limit Maximum number of records to process.
     * @param processor Called to re-process each ready record (e.g. messageFilterService::filterMessage).
     */
    suspend fun consumeRetryQueueIncoming(
        limit: Int,
        processor: suspend (ReceiverRecord<String, ByteArray>) -> Unit
    ) {
        skipRequestIds = skipRetryRepository.getAll()
        failedMessageKafkaHandler.consumeRetryRecords(Direction.IN, limit) { record ->
            processRetryRecord(record, Direction.IN, processor)
        }
    }

    /**
     * Polls the outgoing retry queue and processes each record.
     * Records that are ready to retry are handed to [processor].
     * Records not yet due are re-queued without advancing their retry time.
     *
     * @param limit Maximum number of records to process.
     * @param processor Called to re-process each ready record.
     */
    suspend fun consumeRetryQueueOutgoing(
        limit: Int,
        processor: suspend (ReceiverRecord<String, ByteArray>) -> Unit
    ) {
        if (!config().kafkaErrorQueueOut.active) return
        failedMessageKafkaHandler.consumeRetryRecords(Direction.OUT, limit) { record ->
            processRetryRecord(record, Direction.OUT, processor)
        }
    }

    /**
     * Forces re-processing of a specific message from the incoming retry queue by offset.
     * The retry counter is NOT incremented — this is an operator-initiated re-run.
     *
     * @param offset Kafka offset of the message on the incoming retry queue.
     * @param processor Called to re-process the record.
     */
    suspend fun forceRetryFailedIncomingMessage(
        offset: Long,
        processor: suspend (ReceiverRecord<String, ByteArray>) -> Unit
    ) {
        log.info("Forcing re-run of message on incoming error queue at offset $offset")
        val record = getRetryIncomingRecord(offset)
        if (record == null) {
            log.info("No record in incoming error queue at offset $offset")
            return
        }
        withKafkaLoggingContext(record, isRetry = true) {
            log.info("${record.key()} is being re-run.")
            processor(record)
            log.info("${record.key()} has been re-run.")
        }
    }

    /**
     * Forces re-processing of a specific message from the outgoing retry queue by offset.
     * The retry counter is NOT incremented — this is an operator-initiated re-run.
     *
     * @param offset Kafka offset of the message on the outgoing retry queue.
     * @param processor Called to re-process the record.
     */
    suspend fun forceRetryFailedOutgoingMessage(
        offset: Long,
        processor: suspend (ReceiverRecord<String, ByteArray>) -> Unit
    ) {
        log.info("Forcing re-run of message on outgoing error queue at offset $offset")
        val record = getRetryOutgoingRecord(offset)
        if (record == null) {
            log.info("No record in outgoing error queue at offset $offset")
            return
        }
        withKafkaLoggingContext(record, isRetry = true) {
            log.info("${record.key()} is being re-run.")
            processor(record)
            log.info("${record.key()} has been re-run.")
        }
    }

    private suspend fun processRetryRecord(
        record: ConsumerRecord<String, ByteArray>,
        direction: Direction,
        processor: suspend (ReceiverRecord<String, ByteArray>) -> Unit
    ) {
        val retryableAfter = failedMessageKafkaHandler.parseNextRetryHeader(record)

        if (LocalDateTime.now().isAfter(retryableAfter)) {
            record.asReceiverRecord().retryCounter()
            val currentRetryCount = record.asReceiverRecord().retryCount()
            log.info("Processing retry record ${direction.name} with key ${record.key()}, retryable after $retryableAfter, retry attempt $currentRetryCount")
            if (currentRetryCount >= RETRY_MANY_TIMES_LOGGING_THRESHOLD) {
                log.info("MESSAGE_WITH_MANY_RETRIES: ${direction.name} with key ${record.key()} at offset ${record.offset()}, retry attempt $currentRetryCount")
            }
            processor(record.asReceiverRecord())
        } else {
            log.info("Retry record ${direction.name} with key ${record.key()} is not retryable yet, retryable after $retryableAfter")
            when (direction) {
                Direction.IN -> failedMessageKafkaHandler.sendToRetryQueueIncoming(record.asReceiverRecord())
                Direction.OUT -> failedMessageKafkaHandler.sendToRetryQueueOutgoing(record.asReceiverRecord())
            }
        }
    }

    internal fun getNextRetryTime(record: ReceiverRecord<String, ByteArray>, policy: ErrorRetryPolicy): String {
        val nextInterval = policy.nextInterval(record.retryCount())
        return LocalDateTime.now().plus(nextInterval.toJavaDuration()).toString()
    }

    internal fun decideRetry(requestId: String, ttl: Instant?, retriedAlready: Int, maxRetries: Int, throwable: Throwable? = null): Pair<RetryDecision, String> {
        return when {
            requestId in skipRequestIds -> RetryDecision.NO_RETRY to SKIP_RETRY_MSG
            throwable?.isRecoverableException() == false -> RetryDecision.NO_RETRY to "Unrecoverable exception type ${throwable::class.simpleName}, not retrying"
            (ttl != null && isExpired(ttl)) -> RetryDecision.TTL_EXPIRED to "ebXML TimeToLive expired at $ttl"
            (retriedAlready >= maxRetries) -> RetryDecision.MAX_RETRIES_EXCEEDED to "Retried too many times, max number is $maxRetries, already retried $retriedAlready times"
            (ttl != null) -> RetryDecision.RETRY to "Within ebXML TimeToLive (expires at $ttl), already retried $retriedAlready times"
            else -> RetryDecision.RETRY to "No ebXML TimeToLive but more retries OK, already retried $retriedAlready times"
        }
    }

    internal suspend fun skipRetry(payloadMessage: PayloadMessage) {
        val deleted = skipRetryRepository.delete(payloadMessage.requestId)
        log.info("Skipping retry record with key ${payloadMessage.requestId} (deleted from db: $deleted)")
        eventRegistrationService.registerRetrySkipped(payloadMessage)
    }

    internal enum class RetryDecision { RETRY, TTL_EXPIRED, MAX_RETRIES_EXCEEDED, NO_RETRY }

    internal fun isExpired(ttl: Instant): Boolean {
        return ttl <= Instant.now()
    }

    suspend fun returnMessageError(ebmsPayloadMessage: EbmsMessage, ebmsException: EbmsException, originEmailAddress: String? = null) {
        val messageError = ebmsPayloadMessage.createMessageError(ebmsException.feil).also {
            eventRegistrationService.registerEventMessageDetails(it)
        }

        val validationResult = cpaValidationService.getValidationResult(Direction.OUT, messageError)
        if (!validationResult.valid()) {
            log.warn(
                "Validationresult was: " +
                    validationResult.error?.joinToString(",") { it.descriptionText }
            )
        }
        val recipientAddresses = validationResult.signalEmailAddress.ifEmpty {
            originEmailAddress?.let {
                listOf(EmailAddress(it, EndpointTypeType.ERROR))
            } ?: emptyList()
        }
        if (recipientAddresses.isEmpty()) {
            log.warn(
                messageError.marker(),
                "No recipient address available for outgoing MessageError for message ${messageError.messageId} " +
                    "(CPA validation failed and no origin email address to fall back on)"
            )
        }
        val ebmsDocument = messageError.toEbmsDokument()
        val outgoingDocument = validationResult.payloadProcessing?.signingCertificate?.let {
            ebmsDocument.signer(it)
        } ?: ebmsDocument.also {
            log.warn(
                messageError.marker(),
                "No signing certificate available for outgoing MessageError for message ${messageError.messageId}, sending unsigned"
            )
        }
        signalSender(outgoingDocument, recipientAddresses)
        log.warn(messageError.marker(), "MessageError returned", ebmsException)
    }

    private suspend fun returnMessageErrorSafely(ebmsPayloadMessage: EbmsMessage, ebmsException: EbmsException, originEmailAddress: String? = null) {
        try {
            returnMessageError(ebmsPayloadMessage, ebmsException, originEmailAddress)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error(
                ebmsPayloadMessage.marker(),
                "Failed to return MessageError for message ${ebmsPayloadMessage.messageId}, giving up on the signal",
                e
            )
        }
    }
}

private fun Throwable?.isRecoverableException(): Boolean = (this as? EbmsException)?.isRecoverable() ?: true
