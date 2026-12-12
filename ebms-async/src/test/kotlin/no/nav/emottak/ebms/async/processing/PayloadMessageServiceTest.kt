package no.nav.emottak.ebms.async.processing

import io.github.nomisRev.kafka.receiver.ReceiverRecord
import io.mockk.Runs
import io.mockk.clearAllMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.slot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.nav.emottak.ebms.async.kafka.consumer.FailedMessageKafkaHandler
import no.nav.emottak.ebms.async.kafka.consumer.RETRY_COUNT_HEADER
import no.nav.emottak.ebms.async.kafka.producer.EbmsMessageProducer
import no.nav.emottak.ebms.async.model.MessageReceived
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
import no.nav.emottak.message.model.Acknowledgment
import no.nav.emottak.message.model.Direction
import no.nav.emottak.message.model.EbmsAttachment
import no.nav.emottak.message.model.EbmsDocument
import no.nav.emottak.message.model.EbmsMessage
import no.nav.emottak.message.model.MessageError
import no.nav.emottak.message.model.MessagingCharacteristicsResponse
import no.nav.emottak.message.model.PayloadMessage
import no.nav.emottak.message.model.PayloadProcessing
import no.nav.emottak.message.model.ProcessConfig
import no.nav.emottak.message.model.SignatureDetails
import no.nav.emottak.message.model.ValidationResult
import no.nav.emottak.util.decodeBase64
import no.nav.emottak.utils.common.model.Addressing
import no.nav.emottak.utils.common.model.Party
import no.nav.emottak.utils.common.model.PartyId
import no.nav.emottak.utils.kafka.model.EventType
import org.apache.kafka.clients.producer.RecordMetadata
import org.apache.kafka.common.header.Headers
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.oasis_open.committees.ebxml_cppa.schema.cpp_cpa_2_0.PerMessageCharacteristicsType
import org.w3c.dom.Document
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

class PayloadMessageServiceTest {

    private lateinit var cpaValidationService: CPAValidationService
    private lateinit var processingService: ProcessingService
    private lateinit var ebmsSignalProducer: EbmsMessageProducer
    private lateinit var payloadMessageForwardingService: PayloadMessageForwardingService
    private lateinit var eventRegistrationService: EventRegistrationService
    private lateinit var messageReceivedRepository: MessageReceivedRepository
    private lateinit var retryService: RetryService
    private lateinit var messagePendingAckRepository: MessagePendingAckRepository
    private lateinit var service: PayloadMessageService

    @BeforeEach
    fun setUp() {
        org.apache.xml.security.Init.init()
        clearAllMocks()
        cpaValidationService = mockk()
        processingService = mockk()
        ebmsSignalProducer = mockk()
        payloadMessageForwardingService = mockk()
        eventRegistrationService = mockk<EventRegistrationService>()
        messageReceivedRepository = mockk<MessageReceivedRepository>()
        retryService = mockk<RetryService>()
        messagePendingAckRepository = mockk<MessagePendingAckRepository>()
        every { messagePendingAckRepository.existsForMessageId(any()) } returns false
        coEvery {
            retryService.incomingRetryEval(any(), any(), any(), any())
        } just runs
        mockkStatic(EbmsDocument::signer)
        every {
            any<EbmsDocument>().signer(any())
        } returnsArgument(0)
    }

    private fun initService(enableSignalProducer: Boolean = true, enableRetryQueue: Boolean = true) {
        System.setProperty("EBMS_PAYLOAD_PRODUCER", "true")
        System.setProperty("EBMS_SIGNAL_PRODUCER", enableSignalProducer.toString())
        System.setProperty("EBMS_RETRY_QUEUE", enableRetryQueue.toString())
        service = PayloadMessageService(
            cpaValidationService,
            processingService,
            ebmsSignalProducer,
            payloadMessageForwardingService,
            eventRegistrationService,
            messageReceivedRepository,
            retryService,
            messagePendingAckRepository
        )
    }

    @Test
    fun `process should stop processing if message is duplicate`() = runBlocking {
        initService()
        val (payloadMessage, ebmsMessageSlots, fakeResult) = setupMocks(PerMessageCharacteristicsType.ALWAYS, true)

        service.process(setupReceiverRecordWithoutRetryCountMock(), payloadMessage)

        coVerify(exactly = 1) { cpaValidationService.getMessageCharacteristicsType(payloadMessage) }
        coVerify(exactly = 1) { messageReceivedRepository.isAcknowledged(payloadMessage) }
        coVerify(exactly = 1) { messageReceivedRepository.messageAcknowledged(payloadMessage) }
        coVerify(exactly = 0) { processingService.processAsync(any(), any()) }
        coVerify(exactly = 0) { payloadMessageForwardingService.forwardMessageWithAsyncResponse(any()) }
        coVerify(exactly = 0) { payloadMessageForwardingService.forwardMessageWithAsyncResponseKafka(any()) }
        coVerify(exactly = 1) { eventRegistrationService.registerEventMessageDetails(any()) }
        assertTrue(ebmsMessageSlots[0] is Acknowledgment)
        assertType<Acknowledgment>(ebmsMessageSlots, 0)
        coVerify(exactly = 1) { cpaValidationService.validateOutgoingMessage(any()) }
        coVerify(exactly = 1) {
            eventRegistrationService.runWithEvent(
                EventType.MESSAGE_PLACED_IN_QUEUE,
                EventType.ERROR_WHILE_STORING_MESSAGE_IN_QUEUE,
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        }
        assertTrue(fakeResult.isSuccess)
        coVerify(exactly = 1) { ebmsSignalProducer.publishMessage(key = any(), value = any(), headers = any()) }
    }

    @Test
    fun `process should bypass duplicate check and skip acknowledgment when forceSkipDuplicateCheck is true`() = runBlocking {
        initService()
        // isDuplicate=true simulates a message that would normally be rejected as a duplicate
        val (payloadMessage, _, _) = setupMocks(PerMessageCharacteristicsType.ALWAYS, true, direction = Direction.IN)

        service.process(setupReceiverRecordWithoutRetryCountMock(), payloadMessage, forceSkipDuplicateCheck = true)

        coVerify(exactly = 1) { cpaValidationService.validateIncomingMessage(payloadMessage, true) }
        coVerify(exactly = 1) { processingService.processAsync(payloadMessage, any()) }
        // ...but no acknowledgment is sent back to the sender, since this is an internal rerun
        coVerify(exactly = 0) { messageReceivedRepository.messageAcknowledged(any()) }
        coVerify(exactly = 0) { cpaValidationService.validateOutgoingMessage(any()) }
        coVerify(exactly = 0) { ebmsSignalProducer.publishMessage(key = any(), value = any(), headers = any()) }
    }

    @Test
    fun `process with forceSkipDuplicateCheck should register retry event when retryCount is greater than 0`() = runBlocking {
        initService()
        val (payloadMessage, _, _) = setupMocks(PerMessageCharacteristicsType.ALWAYS, true, direction = Direction.IN)

        service.process(setupReceiverRecordWithRetryCountMock(retryCount = 1), payloadMessage, forceSkipDuplicateCheck = true)

        coVerify(exactly = 1) { eventRegistrationService.registerMessageRetried(payloadMessage, 1) }
        // processWithoutAcknow never sends an acknowledgment, so completion is not registered here
        coVerify(exactly = 0) { eventRegistrationService.registerMessageCompleted(any()) }
    }

    @Test
    fun `process should still return acknowledgment for duplicate message when forceSkipDuplicateCheck is false`() = runBlocking {
        initService()
        val (payloadMessage, _, _) = setupMocks(PerMessageCharacteristicsType.ALWAYS, true, direction = Direction.IN)

        service.process(setupReceiverRecordWithoutRetryCountMock(), payloadMessage, forceSkipDuplicateCheck = false)

        coVerify(exactly = 0) { messageReceivedRepository.messageReceived(any()) }
        coVerify(exactly = 1) { messageReceivedRepository.messageAcknowledged(payloadMessage) }
        coVerify(exactly = 1) { ebmsSignalProducer.publishMessage(key = any(), value = any(), headers = any()) }
    }

    @Test
    fun `process should stop processing and return error response if service is not supported (PasientlisteForesporsel)`() = runBlocking {
        // Må bruke ordentlig retryservice her, siden error response lages/sendes av den
        retryService = RetryService(
            cpaValidationService = cpaValidationService,
            eventRegistrationService = eventRegistrationService,
            failedMessageKafkaHandler = mockk<FailedMessageKafkaHandler>(),
            signalSender = { ebmsDocument, signalResponderEmails ->
                sendSignalResponseToTopic(ebmsSignalProducer, eventRegistrationService, ebmsDocument, signalResponderEmails)
            }
        )
        initService()
        val (payloadMessage, ebmsMessageSlots, fakeResult) = setupMocks(
            duplicateEliminationStrategy = PerMessageCharacteristicsType.ALWAYS,
            isDuplicate = false,
            isUnsupportedService = true,
            givenService = "PasientlisteForesporsel"
        )

        service.process(setupReceiverRecordWithoutRetryCountMock(), payloadMessage)

        coVerify(exactly = 1) { cpaValidationService.getMessageCharacteristicsType(payloadMessage) }
        coVerify(exactly = 1) { messageReceivedRepository.isAcknowledged(payloadMessage) }
        coVerify(exactly = 0) { messageReceivedRepository.messageAcknowledged(payloadMessage) }
        coVerify(exactly = 0) { processingService.processAsync(any(), any()) }
        coVerify(exactly = 0) { payloadMessageForwardingService.forwardMessageWithAsyncResponse(any()) }
        coVerify(exactly = 0) { payloadMessageForwardingService.forwardMessageWithAsyncResponseKafka(any()) }
        coVerify(exactly = 2) { eventRegistrationService.registerEventMessageDetails(any()) }
        coVerify(exactly = 1) {
            eventRegistrationService.registerMessageCompleted(
                ebmsPayloadMessage = any(),
                eventData = "{\"unsupported_service\": \"Tjeneste PasientlisteForesporsel utfaset siden 1. april 2026. Kontakt HDIR for mer informasjon\"}"
            )
        }
        assertTrue(ebmsMessageSlots[0] is PayloadMessage)
        assertTrue(ebmsMessageSlots[1] is MessageError)
        assertType<PayloadMessage>(ebmsMessageSlots, 0)
        assertType<MessageError>(ebmsMessageSlots, 1)
        assertMessageErrorContains(ebmsMessageSlots[1] as MessageError, "Tjeneste PasientlisteForesporsel utfaset siden 1. april 2026. Kontakt HDIR for mer informasjon")
        coVerify(exactly = 1) { cpaValidationService.getValidationResult(any(), any()) }
        coVerify(exactly = 1) {
            eventRegistrationService.runWithEvent(
                EventType.MESSAGE_PLACED_IN_QUEUE,
                EventType.ERROR_WHILE_STORING_MESSAGE_IN_QUEUE,
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        }
        assertTrue(fakeResult.isSuccess)
        coVerify(exactly = 1) { ebmsSignalProducer.publishMessage(key = any(), value = any(), headers = any()) }
    }

    @Test
    fun `process should stop processing and return error response if service is not supported (S-LOM)`() = runBlocking {
        // Må bruke ordentlig retryservice her, siden error response lages/sendes av den
        retryService = RetryService(
            cpaValidationService = cpaValidationService,
            eventRegistrationService = eventRegistrationService,
            failedMessageKafkaHandler = mockk<FailedMessageKafkaHandler>(),
            signalSender = { ebmsDocument, signalResponderEmails ->
                sendSignalResponseToTopic(ebmsSignalProducer, eventRegistrationService, ebmsDocument, signalResponderEmails)
            }
        )
        initService()
        val (payloadMessage, ebmsMessageSlots, _) = setupMocks(PerMessageCharacteristicsType.ALWAYS, false, isUnsupportedService = true, givenService = "S-LOM")

        service.process(setupReceiverRecordWithoutRetryCountMock(), payloadMessage)

        // Sjekker kun feilmeldingen her. Testen for PasientlisteForesporsel verifiserer det øvrige.
        assertTrue(ebmsMessageSlots[0] is PayloadMessage)
        assertTrue(ebmsMessageSlots[1] is MessageError)
        assertType<PayloadMessage>(ebmsMessageSlots, 0)
        assertType<MessageError>(ebmsMessageSlots, 1)
        assertMessageErrorContains(ebmsMessageSlots[1] as MessageError, "Tjeneste 'S-LOM' støttes ikke i Nav. Bruk i stedet 'BehandleKrav'.")
    }

    @Test
    fun `process should stop processing and return error response if service is not supported (S-Svarmelding)`() = runBlocking {
        // Må bruke ordentlig retryservice her, siden error response lages/sendes av den
        retryService = RetryService(
            cpaValidationService = cpaValidationService,
            eventRegistrationService = eventRegistrationService,
            failedMessageKafkaHandler = mockk<FailedMessageKafkaHandler>(),
            signalSender = { ebmsDocument, signalResponderEmails ->
                sendSignalResponseToTopic(ebmsSignalProducer, eventRegistrationService, ebmsDocument, signalResponderEmails)
            }
        )
        initService()
        val (payloadMessage, ebmsMessageSlots, _) = setupMocks(PerMessageCharacteristicsType.ALWAYS, false, isUnsupportedService = true, givenService = "S-Svarmelding")

        service.process(setupReceiverRecordWithoutRetryCountMock(), payloadMessage)

        // Sjekker kun feilmeldingen her. Testen for PasientlisteForesporsel verifiserer det øvrige.
        assertTrue(ebmsMessageSlots[0] is PayloadMessage)
        assertTrue(ebmsMessageSlots[1] is MessageError)
        assertType<PayloadMessage>(ebmsMessageSlots, 0)
        assertType<MessageError>(ebmsMessageSlots, 1)
        assertMessageErrorContains(ebmsMessageSlots[1] as MessageError, "Tjeneste 'S-Svarmelding' støttes ikke i Nav.")
    }

    @Test
    fun `process should process and forward message if not duplicate (IN)`() = runBlocking {
        initService()
        val (payloadMessage, ebmsMessageSlots, fakeResult) = setupMocks(
            PerMessageCharacteristicsType.PER_MESSAGE,
            false,
            direction = Direction.IN
        )

        service.process(setupReceiverRecordWithoutRetryCountMock(), payloadMessage)

        coVerify(exactly = 1) { messageReceivedRepository.isAcknowledged(payloadMessage) }
        coVerify(exactly = 2) { eventRegistrationService.registerEventMessageDetails(any()) }
        assertType<PayloadMessage>(ebmsMessageSlots, 0)
        coVerify(exactly = 1) { messageReceivedRepository.messageAcknowledged(payloadMessage) }
        assertType<Acknowledgment>(ebmsMessageSlots, 1)
        coVerify(exactly = 1) { cpaValidationService.validateIncomingMessage(payloadMessage, true) }
        coVerify(exactly = 1) { processingService.processAsync(payloadMessage, any()) }
        coVerify(exactly = 1) { payloadMessageForwardingService.forwardMessageWithSyncResponse(payloadMessage) }
        coVerify(exactly = 0) { payloadMessageForwardingService.forwardMessageWithAsyncResponse(payloadMessage, any()) }
        coVerify(exactly = 0) { payloadMessageForwardingService.forwardMessageWithAsyncResponseKafka(payloadMessage, any()) }
        coVerify(exactly = 0) { payloadMessageForwardingService.returnMessageResponse(payloadMessage) }
        coVerify(exactly = 1) { cpaValidationService.validateOutgoingMessage(any()) }
        coVerify(exactly = 1) {
            eventRegistrationService.runWithEvent(
                EventType.MESSAGE_PLACED_IN_QUEUE,
                EventType.ERROR_WHILE_STORING_MESSAGE_IN_QUEUE,
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        }
        assertTrue(fakeResult.isSuccess)
        coVerify(exactly = 1) { ebmsSignalProducer.publishMessage(key = any(), value = any(), headers = any()) }
        coVerify(exactly = 0) { eventRegistrationService.registerMessageRetried(any(), any()) }
    }

    @Test
    fun `process should register retry event and still complete when retryCount is greater than 0`() = runBlocking {
        initService()
        val (payloadMessage, _, _) = setupMocks(
            PerMessageCharacteristicsType.PER_MESSAGE,
            false,
            direction = Direction.IN
        )

        service.process(setupReceiverRecordWithRetryCountMock(retryCount = 2), payloadMessage)

        coVerify(exactly = 1) { eventRegistrationService.registerMessageRetried(payloadMessage, 2) }
    }

    @Test
    fun `process should not register message completed when processing fails`() = runBlocking {
        initService()
        val (payloadMessage, _, _) = setupMocks(
            PerMessageCharacteristicsType.PER_MESSAGE,
            false,
            processAsyncThrowsEbmsException = true
        )

        service.process(setupReceiverRecordWithRetryServiceMock(), payloadMessage)

        coVerify(exactly = 0) { eventRegistrationService.registerMessageCompleted(any()) }
    }

    @Test
    fun `process should process and forward message if not duplicate (OUT)`() = runBlocking {
        initService()
        val (payloadMessage, ebmsMessageSlots, fakeResult) = setupMocks(
            PerMessageCharacteristicsType.PER_MESSAGE,
            false,
            direction = Direction.OUT
        )

        service.process(setupReceiverRecordWithoutRetryCountMock(), payloadMessage)

        coVerify(exactly = 1) { messageReceivedRepository.isAcknowledged(payloadMessage) }
        coVerify(exactly = 2) { eventRegistrationService.registerEventMessageDetails(any()) }
        assertType<PayloadMessage>(ebmsMessageSlots, 0)
        coVerify(exactly = 1) { messageReceivedRepository.messageAcknowledged(payloadMessage) }
        assertType<Acknowledgment>(ebmsMessageSlots, 1)
        coVerify(exactly = 1) { cpaValidationService.validateIncomingMessage(payloadMessage, true) }
        coVerify(exactly = 1) { processingService.processAsync(payloadMessage, any()) }
        coVerify(exactly = 0) { payloadMessageForwardingService.forwardMessageWithAsyncResponse(payloadMessage) }
        coVerify(exactly = 0) { payloadMessageForwardingService.forwardMessageWithAsyncResponseKafka(payloadMessage) }
        coVerify(exactly = 1) { payloadMessageForwardingService.returnMessageResponse(payloadMessage) }
        coVerify(exactly = 1) { cpaValidationService.validateOutgoingMessage(any()) }
        coVerify(exactly = 1) {
            eventRegistrationService.runWithEvent(
                EventType.MESSAGE_PLACED_IN_QUEUE,
                EventType.ERROR_WHILE_STORING_MESSAGE_IN_QUEUE,
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        }
        assertTrue(fakeResult.isSuccess)
        coVerify(exactly = 1) { ebmsSignalProducer.publishMessage(key = any(), value = any(), headers = any()) }
    }

    @Test
    fun `process should delegate to retryService if EbmsException is thrown`() = runBlocking {
        initService()
        val (payloadMessage, ebmsMessageSlots, _) = setupMocks(
            PerMessageCharacteristicsType.PER_MESSAGE,
            false,
            processAsyncThrowsEbmsException = true
        )
        val exceptionSlot = slot<Throwable>()

        service.process(setupReceiverRecordWithRetryServiceMock(), payloadMessage)

        coVerify(exactly = 1) { messageReceivedRepository.isAcknowledged(payloadMessage) }
        coVerify(exactly = 1) { eventRegistrationService.registerEventMessageDetails(any()) }
        assertType<PayloadMessage>(ebmsMessageSlots, 0)
        coVerify(exactly = 0) { messageReceivedRepository.messageAcknowledged(any()) }
        coVerify(exactly = 1) { cpaValidationService.validateIncomingMessage(payloadMessage, true) }
        coVerify(exactly = 1) { processingService.processAsync(payloadMessage, any()) }
        coVerify(exactly = 0) { payloadMessageForwardingService.forwardMessageWithAsyncResponse(payloadMessage) }
        coVerify(exactly = 0) { payloadMessageForwardingService.forwardMessageWithAsyncResponseKafka(payloadMessage) }
        coVerify(exactly = 0) { payloadMessageForwardingService.returnMessageResponse(payloadMessage) }
        coVerify(exactly = 0) { cpaValidationService.validateOutgoingMessage(any()) }
        coVerify(exactly = 0) {
            eventRegistrationService.runWithEvent(
                EventType.MESSAGE_PLACED_IN_QUEUE,
                EventType.ERROR_WHILE_STORING_MESSAGE_IN_QUEUE,
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        }
        coVerify(exactly = 0) { ebmsSignalProducer.publishMessage(key = any(), value = any(), headers = any()) }
        coVerify(exactly = 1) { eventRegistrationService.registerUnknownError(any(), capture(exceptionSlot)) }
        assertEquals(EbmsException::class.java.simpleName, exceptionSlot.captured.javaClass.simpleName)
        assertEquals("Processing has failed", exceptionSlot.captured.message)
        coVerify(exactly = 1) { retryService.incomingRetryEval(any(), any(), any(), any()) }
    }

    @Test
    fun `process should delegate to retryService if SignatureException is thrown`() = runBlocking {
        initService()
        val (payloadMessage, ebmsMessageSlots, _) = setupMocks(
            duplicateEliminationStrategy = PerMessageCharacteristicsType.PER_MESSAGE,
            isDuplicate = false,
            validateIncomingThrowsSignatureException = true
        )
        val exceptionSlot = slot<Throwable>()

        service.process(setupReceiverRecordWithRetryServiceMock(), payloadMessage)

        coVerify(exactly = 1) { messageReceivedRepository.isAcknowledged(payloadMessage) }
        coVerify(exactly = 1) { eventRegistrationService.registerEventMessageDetails(any()) }
        assertType<PayloadMessage>(ebmsMessageSlots, 0)
        coVerify(exactly = 0) { messageReceivedRepository.messageAcknowledged(any()) }
        coVerify(exactly = 1) { cpaValidationService.validateIncomingMessage(payloadMessage, true) }
        coVerify(exactly = 1) { eventRegistrationService.registerSignatureValidationFailed(any(), capture(exceptionSlot)) }
        assertIs<SignatureValidationException>(exceptionSlot.captured)
        assertEquals("Signeringsfeil: Signering feilet", exceptionSlot.captured.message)
        coVerify(exactly = 0) { eventRegistrationService.registerUnknownError(any(), any()) }
        coVerify(exactly = 0) { processingService.processAsync(payloadMessage, any()) }
        coVerify(exactly = 0) { payloadMessageForwardingService.forwardMessageWithAsyncResponse(payloadMessage) }
        coVerify(exactly = 0) { payloadMessageForwardingService.forwardMessageWithAsyncResponseKafka(payloadMessage) }
        coVerify(exactly = 0) { payloadMessageForwardingService.returnMessageResponse(payloadMessage) }
        coVerify(exactly = 0) { cpaValidationService.validateOutgoingMessage(any()) }
        coVerify(exactly = 0) {
            eventRegistrationService.runWithEvent(
                EventType.MESSAGE_PLACED_IN_QUEUE,
                EventType.ERROR_WHILE_STORING_MESSAGE_IN_QUEUE,
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        }
        coVerify(exactly = 0) { ebmsSignalProducer.publishMessage(key = any(), value = any(), headers = any()) }
        coVerify(exactly = 1) { retryService.incomingRetryEval(any(), any(), any(), any()) }
    }

    @Test
    fun `process should register certificate validation failure and delegate to retryService if CertificateValidationException is thrown`() = runBlocking {
        initService()
        val (payloadMessage, _, _) = setupMocks(
            duplicateEliminationStrategy = PerMessageCharacteristicsType.PER_MESSAGE,
            isDuplicate = false,
            validateIncomingThrowsCertificateException = true
        )
        val exceptionSlot = slot<CertificateValidationException>()
        val retryExceptionSlot = slot<Throwable>()
        coEvery { retryService.incomingRetryEval(any(), any(), capture(retryExceptionSlot), any()) } just Runs

        service.process(setupReceiverRecordWithoutRetryCountMock(), payloadMessage)

        coVerify(exactly = 1) { eventRegistrationService.registerCertificateValidationFailed(payloadMessage, capture(exceptionSlot)) }
        assertEquals("Sertifikat utløpt", exceptionSlot.captured.message)
        coVerify(exactly = 0) { eventRegistrationService.registerSignatureValidationFailed(any(), any()) }
        coVerify(exactly = 0) { eventRegistrationService.registerUnknownError(any(), any()) }
        coVerify(exactly = 0) { messageReceivedRepository.messageAcknowledged(any()) }
        coVerify(exactly = 0) { processingService.processAsync(payloadMessage, any()) }
        coVerify(exactly = 0) { ebmsSignalProducer.publishMessage(key = any(), value = any(), headers = any()) }
        coVerify(exactly = 1) { retryService.incomingRetryEval(any(), payloadMessage, any(), any()) }
        assertIs<CertificateValidationException>(retryExceptionSlot.captured)
        assertFalse((retryExceptionSlot.captured as CertificateValidationException).isRecoverable())
    }

    @Test
    fun `process should delegate to retryService if its not EbmsException nor SignatureException`() = runBlocking {
        initService()
        val (payloadMessage, ebmsMessageSlots, fakeResult) = setupMocks(
            duplicateEliminationStrategy = PerMessageCharacteristicsType.PER_MESSAGE,
            isDuplicate = false,
            processSyncThrowsUnknownException = true
        )
        val exceptionSlot = slot<Throwable>()

        service.process(setupReceiverRecordWithRetryServiceMock(), payloadMessage)

        coVerify(exactly = 1) { messageReceivedRepository.isAcknowledged(payloadMessage) }
        coVerify(exactly = 1) { eventRegistrationService.registerEventMessageDetails(any()) }
        assertType<PayloadMessage>(ebmsMessageSlots, 0)
        coVerify(exactly = 0) { messageReceivedRepository.messageAcknowledged(any()) }
        coVerify(exactly = 1) { cpaValidationService.validateIncomingMessage(payloadMessage, true) }
        coVerify(exactly = 1) { processingService.processAsync(payloadMessage, any()) }
        coVerify(exactly = 1) { payloadMessageForwardingService.forwardMessageWithSyncResponse(payloadMessage) }
        coVerify(exactly = 0) { payloadMessageForwardingService.forwardMessageWithAsyncResponse(payloadMessage, any()) }
        coVerify(exactly = 0) { payloadMessageForwardingService.forwardMessageWithAsyncResponseKafka(payloadMessage, any()) }
        coVerify(exactly = 0) { payloadMessageForwardingService.returnMessageResponse(payloadMessage) }
        coVerify(exactly = 0) { cpaValidationService.validateOutgoingMessage(any()) }
        coVerify(exactly = 0) {
            eventRegistrationService.runWithEvent(
                EventType.MESSAGE_PLACED_IN_QUEUE,
                EventType.ERROR_WHILE_STORING_MESSAGE_IN_QUEUE,
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        }
        assertTrue(fakeResult.isSuccess)
        coVerify(exactly = 0) { ebmsSignalProducer.publishMessage(key = any(), value = any(), headers = any()) }
        coVerify(exactly = 1) { eventRegistrationService.registerUnknownError(any(), capture(exceptionSlot)) }
        assertEquals(Exception::class.simpleName, exceptionSlot.captured.javaClass.simpleName)
        assertEquals("Unexpected exception", exceptionSlot.captured.message)
        coVerify(exactly = 1) { retryService.incomingRetryEval(any(), any(), any(), any()) }
    }

    @Test
    fun `sendResponseToTopic should not publish message if kafkaSignalProducer is not active`() = runBlocking {
        initService(enableSignalProducer = false)
        val (payloadMessage, ebmsMessageSlots, _) = setupMocks(PerMessageCharacteristicsType.ALWAYS, true)

        service.process(setupReceiverRecordWithoutRetryCountMock(), payloadMessage)

        coVerify(exactly = 1) { cpaValidationService.getMessageCharacteristicsType(payloadMessage) }
        coVerify(exactly = 1) { messageReceivedRepository.isAcknowledged(payloadMessage) }
        coVerify(exactly = 0) { processingService.processAsync(any(), any()) }
        coVerify(exactly = 0) { payloadMessageForwardingService.forwardMessageWithAsyncResponse(any()) }
        coVerify(exactly = 0) { payloadMessageForwardingService.forwardMessageWithAsyncResponseKafka(any()) }
        coVerify(exactly = 1) { messageReceivedRepository.messageAcknowledged(payloadMessage) }
        coVerify(exactly = 1) { eventRegistrationService.registerEventMessageDetails(any()) }
        assertTrue(ebmsMessageSlots[0] is Acknowledgment)
        coVerify(exactly = 1) { cpaValidationService.validateOutgoingMessage(any()) }
        coVerify(exactly = 0) {
            eventRegistrationService.runWithEvent(
                EventType.MESSAGE_PLACED_IN_QUEUE,
                EventType.ERROR_WHILE_STORING_MESSAGE_IN_QUEUE,
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        }
        coVerify(exactly = 0) { ebmsSignalProducer.publishMessage(key = any(), value = any(), headers = any()) }
    }

    @Test
    fun `process should delegate to retryService if SignatureException is thrown even when kafkaErrorQueue is not active`() = runBlocking {
        initService(enableRetryQueue = false)
        val (payloadMessage, ebmsMessageSlots, _) = setupMocks(
            duplicateEliminationStrategy = PerMessageCharacteristicsType.PER_MESSAGE,
            isDuplicate = false,
            processAsyncThrowsEbmsException = true
        )

        service.process(setupReceiverRecordWithRetryServiceMock(), payloadMessage)

        coVerify(exactly = 1) { messageReceivedRepository.isAcknowledged(payloadMessage) }
        coVerify(exactly = 1) { eventRegistrationService.registerEventMessageDetails(any()) }
        assertType<PayloadMessage>(ebmsMessageSlots, 0)
        coVerify(exactly = 0) { messageReceivedRepository.messageAcknowledged(any()) }
        coVerify(exactly = 1) { cpaValidationService.validateIncomingMessage(payloadMessage, true) }
        coVerify(exactly = 1) { processingService.processAsync(payloadMessage, any()) }
        coVerify(exactly = 0) { payloadMessageForwardingService.forwardMessageWithAsyncResponse(payloadMessage) }
        coVerify(exactly = 0) { payloadMessageForwardingService.forwardMessageWithAsyncResponseKafka(payloadMessage) }
        coVerify(exactly = 0) { payloadMessageForwardingService.returnMessageResponse(payloadMessage) }
        coVerify(exactly = 0) { cpaValidationService.validateOutgoingMessage(any()) }
        coVerify(exactly = 0) {
            eventRegistrationService.runWithEvent(
                EventType.MESSAGE_PLACED_IN_QUEUE,
                EventType.ERROR_WHILE_STORING_MESSAGE_IN_QUEUE,
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        }
        coVerify(exactly = 0) { ebmsSignalProducer.publishMessage(key = any(), value = any(), headers = any()) }
        coVerify(exactly = 1) { retryService.incomingRetryEval(any(), any(), any(), any()) }
    }

    @Test
    fun `isDuplicateMessage returns true for PerMessage strategy with message duplicateElimination`() = runBlocking {
        initService(enableSignalProducer = false)
        val payloadMessage = createPayloadMessage()
        coEvery { cpaValidationService.getMessageCharacteristicsType(payloadMessage) } returns
            createMessageCharacteristicsResponse(duplicateElimination = PerMessageCharacteristicsType.PER_MESSAGE)
        coEvery { messageReceivedRepository.isAcknowledged(payloadMessage) } returns true

        val result = service.isDuplicateMessage(payloadMessage)

        assertTrue(result)
    }

    @Test
    fun `isDuplicateMessage returns false for PerMessage strategy without message duplicateElimination`() = runBlocking {
        initService(enableSignalProducer = false)
        val payloadMessage = mockk<PayloadMessage>(relaxed = true)
        every { payloadMessage.duplicateElimination } returns false
        coEvery { cpaValidationService.getMessageCharacteristicsType(payloadMessage) } returns
            createMessageCharacteristicsResponse(duplicateElimination = PerMessageCharacteristicsType.PER_MESSAGE)

        val result = service.isDuplicateMessage(payloadMessage)

        assertFalse(result)
    }

    @Test
    fun `isDuplicateMessage returns true for ALWAYS strategy`() = runBlocking {
        initService(enableSignalProducer = false)
        val payloadMessage = createPayloadMessage()
        coEvery { cpaValidationService.getMessageCharacteristicsType(payloadMessage) } returns
            createMessageCharacteristicsResponse(duplicateElimination = PerMessageCharacteristicsType.ALWAYS)
        coEvery { messageReceivedRepository.isAcknowledged(payloadMessage) } returns true

        val result = service.isDuplicateMessage(payloadMessage)

        assertTrue(result)
    }

    @Test
    fun `isDuplicateMessage returns false for no duplicate strategy`() = runBlocking {
        initService(enableSignalProducer = false)
        val payloadMessage = mockk<PayloadMessage>(relaxed = true)
        coEvery { cpaValidationService.getMessageCharacteristicsType(payloadMessage) } returns
            createMessageCharacteristicsResponse(duplicateElimination = PerMessageCharacteristicsType.NEVER)

        val result = service.isDuplicateMessage(payloadMessage)

        assertFalse(result)
    }

    private fun setupMocks(
        duplicateEliminationStrategy: PerMessageCharacteristicsType,
        isDuplicate: Boolean,
        direction: Direction = Direction.IN,
        isUnsupportedService: Boolean = false,
        processAsyncThrowsEbmsException: Boolean = false,
        validateIncomingThrowsSignatureException: Boolean = false,
        validateIncomingThrowsCertificateException: Boolean = false,
        processSyncThrowsUnknownException: Boolean = false,
        validateOutgoingThrowsException: Boolean = false,
        givenService: String? = "HarBorgerFrikortMengde"
    ): Triple<PayloadMessage, MutableList<EbmsMessage>, Result<RecordMetadata>> {
        val payloadMessage = createPayloadMessage(givenService = givenService)
        val ebmsMessageSlots = mutableListOf<EbmsMessage>()
        val fakeResult = Result.success(mockk<RecordMetadata>())
        val lambdaSlot = slot<(suspend () -> Result<RecordMetadata>)>()

        coEvery { cpaValidationService.getMessageCharacteristicsType(payloadMessage) } returns createMessageCharacteristicsResponse(duplicateElimination = duplicateEliminationStrategy)
        coEvery { messageReceivedRepository.messageReceived(payloadMessage) } returns payloadMessage.requestId
        coEvery { messageReceivedRepository.messageAcknowledged(payloadMessage) } returns payloadMessage.requestId
        coEvery { messageReceivedRepository.isAcknowledged(payloadMessage) } returns isDuplicate
        coEvery { eventRegistrationService.registerEventMessageDetails(capture(ebmsMessageSlots)) } returns Unit
        coEvery { cpaValidationService.getValidationResult(any(), any()) } returns validValidationResult()

        if (isUnsupportedService) {
            val msg = if (UNSUPPORTED_SERVICES.containsKey(givenService)) UNSUPPORTED_SERVICES[givenService] else "Ukjent service!"
            coEvery {
                eventRegistrationService.registerMessageCompleted(
                    ebmsPayloadMessage = any(),
                    eventData = "{\"unsupported_service\": \"$msg\"}"
                )
            } returns Unit
        }

        if (validateIncomingThrowsSignatureException) {
            coEvery { cpaValidationService.validateIncomingMessage(payloadMessage, true) } throws SignatureValidationException(
                "Signeringsfeil: Signering feilet"
            )
            coEvery { eventRegistrationService.registerSignatureValidationFailed(payloadMessage, any()) } returns Unit
            coEvery { eventRegistrationService.registerUnknownError(any(), any()) } returns Unit
        } else if (validateIncomingThrowsCertificateException) {
            coEvery { cpaValidationService.validateIncomingMessage(payloadMessage, true) } throws CertificateValidationException(
                "Sertifikat utløpt",
                recoverable = false
            )
            coEvery { eventRegistrationService.registerCertificateValidationFailed(payloadMessage, any()) } returns Unit
            coEvery { eventRegistrationService.registerSignatureValidationFailed(any(), any()) } returns Unit
            coEvery { eventRegistrationService.registerUnknownError(any(), any()) } returns Unit
        } else {
            coEvery { cpaValidationService.validateIncomingMessage(payloadMessage, true) } returns validValidationResult()
            coEvery { eventRegistrationService.registerSignatureValidated(payloadMessage, any()) } returns Unit
        }

        if (validateOutgoingThrowsException) {
            coEvery { cpaValidationService.validateOutgoingMessage(any()) } throws Exception("Unexpected exception")
        } else {
            coEvery { cpaValidationService.validateOutgoingMessage(any()) } returns mockk(relaxed = true)
        }

        if (processAsyncThrowsEbmsException) {
            coEvery { processingService.processAsync(any(), any()) } throws EbmsException("Processing has failed")
            coEvery { eventRegistrationService.registerUnknownError(any(), any()) } returns Unit
        } else {
            coEvery { processingService.processAsync(any(), any()) } returns Pair(payloadMessage, direction)
        }

        if (processSyncThrowsUnknownException) {
            coEvery { payloadMessageForwardingService.forwardMessageWithSyncResponse(any()) } throws Exception("Unexpected exception")
            coEvery { eventRegistrationService.registerUnknownError(any(), any()) } returns Unit
        } else {
            coEvery { payloadMessageForwardingService.forwardMessageWithSyncResponse(any()) } just Runs
        }

        coEvery { payloadMessageForwardingService.forwardMessageWithAsyncResponse(any(), any()) } just Runs
        coEvery { payloadMessageForwardingService.forwardMessageWithAsyncResponseKafka(any(), any()) } just Runs
        coEvery { payloadMessageForwardingService.returnMessageResponse(any()) } just Runs
        coEvery { eventRegistrationService.registerEventMessageDetails(capture(ebmsMessageSlots)) } returns Unit
        coEvery { eventRegistrationService.registerMessageCompleted(any()) } returns Unit
        coEvery { eventRegistrationService.registerMessageRetried(any(), any()) } returns Unit
        coEvery { ebmsSignalProducer.publishMessage(any(), any(), any()) } returns fakeResult
        coEvery {
            eventRegistrationService.runWithEvent<Result<RecordMetadata>>(
                EventType.MESSAGE_PLACED_IN_QUEUE,
                EventType.ERROR_WHILE_STORING_MESSAGE_IN_QUEUE,
                any(),
                any(),
                any(),
                any(),
                any(),
                capture(lambdaSlot)
            )
        } coAnswers { lambdaSlot.captured() }
        return Triple(payloadMessage, ebmsMessageSlots, fakeResult)
    }

    private fun setupReceiverRecordWithoutRetryCountMock(): ReceiverRecord<String, ByteArray> {
        val receiverRecord = mockk<ReceiverRecord<String, ByteArray>>(relaxed = true)
        val headers = mockk<Headers>()
        coEvery { headers.lastHeader(any()) } returns null
        coEvery { receiverRecord.headers() } returns headers
        return receiverRecord
    }

    private fun setupReceiverRecordWithRetryCountMock(retryCount: Int): ReceiverRecord<String, ByteArray> {
        val receiverRecord = mockk<ReceiverRecord<String, ByteArray>>(relaxed = true)
        val headers = mockk<Headers>(relaxed = true)
        val retryCountHeader = mockk<org.apache.kafka.common.header.Header>()
        coEvery { retryCountHeader.value() } returns retryCount.toString().toByteArray()
        coEvery { headers.lastHeader(RETRY_COUNT_HEADER) } returns retryCountHeader
        coEvery { receiverRecord.headers() } returns headers
        return receiverRecord
    }

    private fun setupReceiverRecordWithRetryServiceMock(): ReceiverRecord<String, ByteArray> {
        val receiverRecord = mockk<ReceiverRecord<String, ByteArray>>(relaxed = true)
        coEvery { receiverRecord.key() } returns "key"
        coEvery { receiverRecord.value() } returns "value".toByteArray()
        coEvery { retryService.incomingRetryEval(any(), any(), any(), any()) } just Runs
        coEvery { retryService.outgoingRetryEval(any(), any(), any(), any()) } just Runs
        return receiverRecord
    }

    private inline fun <reified T : EbmsMessage> assertType(ebmsMessageSlots: MutableList<EbmsMessage>, i: Int) {
        assertTrue(
            ebmsMessageSlots[i] is T,
            "ebmsMessageSlots[$i] er ikke ${T::class.simpleName}, men ${ebmsMessageSlots[0].javaClass.name}"
        )
    }

    @Test
    fun `process should forward Sykmelding asynchronously to send-in with partnerId`() = runBlocking {
        assertForwardedAsynchronously(MessageType.SYKMELDING)
    }

    @Test
    fun `process should forward Trekkopplysning asynchronously to send-in with partnerId`() = runBlocking {
        assertForwardedAsynchronously(MessageType.TREKKOPPLYSNING)
    }

    @Test
    fun `process should forward Inntektsforesporsel synchronously to send-in`() = runBlocking {
        initService()
        val (payloadMessage, _, _) = setupMocks(
            PerMessageCharacteristicsType.PER_MESSAGE,
            false,
            direction = Direction.IN,
            givenService = MessageType.INNTEKTSFORESPORSEL.serviceName
        )

        service.process(setupReceiverRecordWithoutRetryCountMock(), payloadMessage)

        coVerify(exactly = 1) { payloadMessageForwardingService.forwardMessageWithSyncResponse(payloadMessage) }
        coVerify(exactly = 0) { payloadMessageForwardingService.forwardMessageWithAsyncResponse(any(), any()) }
        coVerify(exactly = 0) { payloadMessageForwardingService.forwardMessageWithAsyncResponseKafka(any(), any()) }
    }

    @Test
    fun `process should delegate to retryService if async send-in fails`() = runBlocking {
        initService()
        val (payloadMessage, ebmsMessageSlots, _) = setupMocks(
            PerMessageCharacteristicsType.PER_MESSAGE,
            false,
            direction = Direction.IN,
            givenService = MessageType.SYKMELDING.serviceName
        )
        val ebmsException = EbmsException("send-in failed")
        coEvery {
            payloadMessageForwardingService.forwardMessageWithAsyncResponse(any(), any())
        } throws ebmsException
        coEvery {
            eventRegistrationService.registerUnknownError(
                ebmsPayloadMessage = any(),
                throwable = ebmsException
            )
        } returns Unit

        service.process(setupReceiverRecordWithRetryServiceMock(), payloadMessage)

        coVerify(exactly = 1) { payloadMessageForwardingService.forwardMessageWithAsyncResponse(payloadMessage, any()) }
        coVerify(exactly = 1) { eventRegistrationService.registerUnknownError(any(), ebmsException) }
        coVerify(exactly = 1) { retryService.incomingRetryEval(any(), any(), any(), any()) }
        coVerify(exactly = 0) { messageReceivedRepository.messageAcknowledged(payloadMessage) }
        assertTrue(ebmsMessageSlots.none { it is Acknowledgment })
    }

    private suspend fun assertForwardedAsynchronously(messageType: MessageType) {
        initService()
        val (payloadMessage, ebmsMessageSlots, _) = setupMocks(
            PerMessageCharacteristicsType.PER_MESSAGE,
            false,
            direction = Direction.IN,
            givenService = messageType.serviceName
        )
        coEvery {
            cpaValidationService.validateIncomingMessage(payloadMessage, true)
        } returns validValidationResult().copy(partnerId = 42L)

        service.process(setupReceiverRecordWithoutRetryCountMock(), payloadMessage)

        coVerify(exactly = 1) { payloadMessageForwardingService.forwardMessageWithAsyncResponse(payloadMessage, 42L) }
        coVerify(exactly = 0) { payloadMessageForwardingService.forwardMessageWithAsyncResponseKafka(any(), any()) }
        coVerify(exactly = 0) { payloadMessageForwardingService.forwardMessageWithSyncResponse(any()) }
        coVerify(exactly = 0) { payloadMessageForwardingService.returnMessageResponse(any()) }
        coVerify(exactly = 1) { messageReceivedRepository.messageAcknowledged(payloadMessage) }
        assertTrue(ebmsMessageSlots.any { it is Acknowledgment })
    }

    @Test
    fun `processOutboundResponse should skip processing when message already exists in DB`() = runBlocking {
        initService()
        val payloadMessage = createPayloadMessage()
        every { messagePendingAckRepository.existsForMessageId(payloadMessage.messageId) } returns true
        val record = setupReceiverRecordWithRetryServiceMock()

        service.processOutboundResponse(record, payloadMessage)

        coVerify(exactly = 0) { payloadMessageForwardingService.returnMessageResponse(any()) }
        coVerify(exactly = 0) { retryService.outgoingRetryEval(any(), any(), any(), any()) }
    }

    @Test
    fun `processOutboundResponse should delegate to returnMessageResponse when message not yet in DB`() = runBlocking {
        initService()
        val payloadMessage = createPayloadMessage()
        every { messagePendingAckRepository.existsForMessageId(payloadMessage.messageId) } returns false
        coEvery { payloadMessageForwardingService.returnMessageResponse(payloadMessage) } just Runs
        val record = setupReceiverRecordWithRetryServiceMock()

        service.processOutboundResponse(record, payloadMessage)

        coVerify(exactly = 1) { payloadMessageForwardingService.returnMessageResponse(payloadMessage) }
    }

    @Test
    fun `concurrent incoming duplicates cannot both pass the business duplicate check`() = runBlocking {
        withTimeout(5.seconds) {
            initService()
            val (payload, _, _) = setupMocks(PerMessageCharacteristicsType.ALWAYS, false)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val acknowledged = AtomicBoolean()
            every { messageReceivedRepository.isAcknowledged(payload) } answers { acknowledged.get() }
            every { messageReceivedRepository.messageAcknowledged(payload) } answers {
                acknowledged.set(true)
                payload.requestId
            }
            coEvery { cpaValidationService.validateIncomingMessage(payload, true) } coAnswers {
                entered.complete(Unit)
                release.await()
                validValidationResult()
            }
            val first = async { service.process(setupReceiverRecordWithoutRetryCountMock(), payload) }
            entered.await()
            val second = async(start = CoroutineStart.UNDISPATCHED) {
                service.process(setupReceiverRecordWithoutRetryCountMock(), payload)
            }
            coVerify(exactly = 1) { cpaValidationService.getMessageCharacteristicsType(payload) }
            release.complete(Unit)
            first.await()
            second.await()
            coVerify(exactly = 1) { cpaValidationService.validateIncomingMessage(payload, true) }
            coVerify(exactly = 2) { messageReceivedRepository.messageAcknowledged(payload) }
        }
    }

    @Test
    fun `outgoing duplicates serialize while unrelated business messages can proceed`() = runBlocking {
        withTimeout(5.seconds) {
            initService()
            val payload = createPayloadMessage()
            val other = payload.copy(messageId = "other-message")
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val stored = AtomicBoolean()
            every { messagePendingAckRepository.existsForMessageId(payload.messageId) } answers { stored.get() }
            coEvery { payloadMessageForwardingService.returnMessageResponse(payload) } coAnswers {
                entered.complete(Unit)
                release.await()
                stored.set(true)
            }
            coEvery { payloadMessageForwardingService.returnMessageResponse(other) } just Runs
            val first = async { service.processOutboundResponse(setupReceiverRecordWithRetryServiceMock(), payload) }
            entered.await()
            val duplicate = async(start = CoroutineStart.UNDISPATCHED) {
                service.processOutboundResponse(setupReceiverRecordWithRetryServiceMock(), payload)
            }
            service.processOutboundResponse(setupReceiverRecordWithRetryServiceMock(), other)
            coVerify(exactly = 1) { payloadMessageForwardingService.returnMessageResponse(other) }
            release.complete(Unit)
            first.await()
            duplicate.await()
            coVerify(exactly = 1) { payloadMessageForwardingService.returnMessageResponse(payload) }
        }
    }

    @Test
    fun `processing timeout propagates without business retries and releases duplicate lock`() = runBlocking {
        initService()
        val (payload, _, _) = setupMocks(PerMessageCharacteristicsType.ALWAYS, false)
        coEvery { cpaValidationService.getMessageCharacteristicsType(payload) } coAnswers { awaitCancellation() }
        assertFailsWith<kotlinx.coroutines.TimeoutCancellationException> {
            withTimeout(100.milliseconds) { service.process(setupReceiverRecordWithoutRetryCountMock(), payload) }
        }
        coVerify(exactly = 0) { retryService.incomingRetryEval(any(), any(), any(), any()) }
        coEvery { cpaValidationService.getMessageCharacteristicsType(payload) } returns
            createMessageCharacteristicsResponse(duplicateElimination = PerMessageCharacteristicsType.ALWAYS)
        withTimeout(5.seconds) { service.process(setupReceiverRecordWithoutRetryCountMock(), payload) }
    }

    @Test
    fun `outbound responses enrich receiver with sender HER or ENH ID from incoming message`() = runBlocking {
        initService()
        for ((senderId, type) in listOf("8090595" to "HER", "984886136" to "ENH")) {
            val payload = createPayloadMessage(givenService = "Sykmelding").copy(refToMessageId = "incoming-$senderId")
            val incoming = MessageReceived(
                referenceId = Uuid.random(),
                conversationId = "original-conversation",
                messageId = payload.refToMessageId!!,
                refToMessageId = null,
                cpaId = "original-cpa",
                senderRole = "Behandler",
                senderId = senderId,
                receiverRole = "NAV",
                receiverId = "79768",
                service = "Sykmelding",
                action = "Sykmelding",
                receivedAt = Instant.now(),
                acknowledged = true
            )
            every { messageReceivedRepository.getByMessageId(incoming.messageId) } returns incoming
            val forwarded = slot<PayloadMessage>()
            coEvery { payloadMessageForwardingService.returnMessageResponse(capture(forwarded)) } just Runs

            service.processOutboundResponse(setupReceiverRecordWithRetryServiceMock(), payload)

            assertEquals(Party(listOf(PartyId(type, senderId)), "Behandler"), forwarded.captured.addressing.to)
            assertEquals("original-cpa", forwarded.captured.cpaId)
            assertEquals("original-conversation", forwarded.captured.conversationId)
            assertEquals(payload.addressing.from, forwarded.captured.addressing.from)
        }
    }
}

fun validValidationResult() = ValidationResult(
    payloadProcessing = PayloadProcessing(
        signingCertificate = SignatureDetails(
            certificate = decodeBase64(
                "MIIF3zCCA8egAwIBAgIUTFQqzHCi+o62PJCnT1/vvKuoPiIwDQYJKoZIhvcNAQELBQAwezEmMCQGA1UEAwwdTmF2VGVzdCBDZXJ0aWZpY2F0ZSBBdXRob3JpdHkxCzAJBgNVBAYTAk5PMQ0wCwYDVQQIDARPU0xPMQ0wCwYDVQQHDARPU0xPMSYwJAYDVQQKDB1OYXZUZXN0IENlcnRpZmljYXRlIEF1dGhvcml0eTAeFw0yNTAyMDcxMTQ0NTFaFw0yNzAyMDcxMTQ0NTFaMHwxJjAkBgNVBAMMHVRFU1QgQVJCRUlEIE9HIFZFTEZFUkRTRVRBVEVOMQswCQYDVQQGEwJOTzENMAsGA1UECAwET1NMTzENMAsGA1UEBwwET1NMTzEnMCUGA1UECgweVEVTVCBBUkJFSURTIE9HIFZFTEZFUkRTRVRBVEVOMIICIjANBgkqhkiG9w0BAQEFAAOCAg8AMIICCgKCAgEA0bGWnySeAUvAv6EWD09zZ5Rij5zBA1XMcMkLNddYHyQJ3F6HrSyEd5FaD0VnK5qwGe/amMQ+0MVZh4hham/UQQSrOOkB9UYOypxytlmRcmRm8NCgoySIBgj2NqtLcMhOVDF93wo+JNJ7Kbj0j/uod2VN8nBXlbZEM1/8z7NIgHp8jVLbq4YDkswL7U3Rg/fXfXuZEufVgkkJYNcQsCgD7TuUVqkLOjnpC8v+p6nFy8WPJqBNZTtep+iMia7CZOXPr9bvdQEkTc44cPablX+5xGV503f7iWlPr9yk2orqUYPozYw+VIdx9VyvpNq1B1xE32FFV4IUv9kkd+Uhs+Ry5r0QMi7395nAPoBO7GF9oxMqO1wgGXH/CrBg1iC3y9dyAuwLG0GVf9lPl1y/CejOKNY2drrKBYM8008VDKUIVSC8rknMoTIQTCtSFCHM+NN8BQM8g7hZ+1dBa8o/tA88f0MePYeQ5oEbz9c02UiNuYnEn/N7o+Qx3JF5i5sep3csE/ap7wHdghf7zqCI+pSsUwf96jVttmpORuJXplzRk7ztwa+ecWytqWkWuWkmIL+bvFmWNEsn1MxqXNw4ZyZExuYm58Z/JjK2YsiQmJzt6aX1Wn8YoHGV71QCgHKIaZMkUEfKtqkcIBcw6dwXN6dCK9gxmt3clygvnX3Tv34es8sCAwEAAaNaMFgwFgYDVR0gBA8wDTALBglghEIBGgEACQkwHQYDVR0OBBYEFLS+0e4nlpbEW/1I2oob8J0YtFUhMB8GA1UdIwQYMBaAFHVApns8ZKy5ZV/Tvs9hSPtGqOS9MA0GCSqGSIb3DQEBCwUAA4ICAQAfAD4QCgukaytg6FjhvVl+ujLH/jXGiSuxRAQFw+pSqocUNPEY8lbYdtwFhJoWXbvqJuqSaaU45GWsQFhUddQvP3PIkhYhZQ6cJcEO0ILquKBmvWIRv3XcLrMMVI5ZhDebu0bPhPw0uOWqGzSxVLL3gWLKjYK/eEpBp2RZ+qLpgT67tXPAAPo0sJwthOZCw2ErslHyFGcCc6giK12vOI+Tqd6AjgJFR3ECG5Qbwb4YyBYf7UAJ96CWvX2jMh0r7F2c26Wh3Wuh1weq9h5EARRDKNi9lRKxBDLNFWgBEHAnKUI4yVOWEgrsE0THj4ZbcDfVa3icZtmg/AevDP0kjGbs+rxanpADpT85U22XH2TTucJdmfvT9zFlSdFP+sycYH+JKm3JLfY6KKNuwzQ9ZrsAKIqt5rNq4NGR3rUzr8R4oduaS0d+zqaoiFpW0wi92t5tgbY3jHXaAIRO6+YVbx48+ERBokfc8ELvwfCKuuHlIl3d6kO2/zxVkIejW+0tBf5NywpKF1Qj9o6i0Clbeq1Q7R5XCOGOyQLTnVmYD8iVnlyHksEo0NWUOw9EoLL7kw81AtSx3BojjbR6B0bt1HU8zZpf4tx9/3OHa41OUHlakBGMZGKy08N7Azc/5tvWdtOA2xGnWELA+TSZLq5/saVHWRsAkjrAgx98MUYtyI61oA==".toByteArray()
            ),
            signatureAlgorithm = "sha256WithRSAEncryption",
            hashFunction = ""
        ),
        encryptionCertificate = byteArrayOf(),
        processConfig = ProcessConfig(
            kryptering = false,
            komprimering = false,
            signering = false,
            internformat = false,
            validering = false,
            apprec = false,
            ocspSjekk = false,
            juridiskLogg = false,
            adapter = null,
            errorAction = null
        )
    )
)

fun createPayloadMessage(document: Document? = null, givenService: String? = "HarBorgerFrikortMengde") = PayloadMessage(
    requestId = Uuid.random().toString(),
    messageId = Uuid.random().toString(),
    conversationId = Uuid.random().toString(),
    cpaId = "123",
    addressing = createValidAddressing(givenService!!),
    payload = EbmsAttachment(
        bytes = byteArrayOf(),
        contentType = ""
    ),
    document = document,
    refToMessageId = null,
    duplicateElimination = true
)

fun createValidAddressing(givenService: String) = Addressing(
    to = Party(
        listOf(
            PartyId(
                type = "HER",
                value = "79768"
            )
        ),
        role = "Frikortregister"
    ),
    from = Party(
        listOf(
            PartyId(
                type = "HER",
                value = "123456"
            )
        ),
        role = "Behandler"
    ),
    service = givenService,
    action = "EgenandelForesporsel"
)

fun createMessageCharacteristicsResponse(
    ackRequested: PerMessageCharacteristicsType = PerMessageCharacteristicsType.PER_MESSAGE,
    ackSignatureRequested: PerMessageCharacteristicsType = PerMessageCharacteristicsType.PER_MESSAGE,
    duplicateElimination: PerMessageCharacteristicsType = PerMessageCharacteristicsType.PER_MESSAGE
) = MessagingCharacteristicsResponse(
    requestId = Uuid.random().toString(),
    ackRequested = ackRequested,
    ackSignatureRequested = ackSignatureRequested,
    duplicateElimination = duplicateElimination
)

private fun assertMessageErrorContains(msgError: MessageError, expected: String) {
    assertTrue(
        msgError.feil.toString().contains(expected),
        "Forventet at '%s' inneholdt '%s'".format(msgError.feil, expected)
    )
}
