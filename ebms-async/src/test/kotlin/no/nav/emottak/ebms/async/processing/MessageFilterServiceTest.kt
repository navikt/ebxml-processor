package no.nav.emottak.ebms.async.processing

import io.github.nomisRev.kafka.receiver.ReceiverRecord
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.http.HttpStatusCode
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.clearAllMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import no.nav.emottak.ebms.SmtpTransportClient
import no.nav.emottak.ebms.async.incrementFirstFailure
import no.nav.emottak.ebms.async.kafka.consumer.FailedMessageKafkaHandler
import no.nav.emottak.ebms.async.kafka.consumer.REASON_FORCED_RETRY
import no.nav.emottak.ebms.async.kafka.consumer.RETRY_COUNT_HEADER
import no.nav.emottak.ebms.async.kafka.consumer.RETRY_REASON
import no.nav.emottak.ebms.async.util.EventRegistrationServiceFake
import no.nav.emottak.message.model.AsyncPayload
import org.apache.kafka.common.header.internals.RecordHeaders
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.ConnectException
import kotlin.uuid.Uuid

class MessageFilterServiceTest {

    val payloadMessageService = mockk<PayloadMessageService>()
    val signalMessageService = mockk<SignalMessageService>()
    val smtpTransportClient = mockk<SmtpTransportClient>()
    val eventRegistrationService = EventRegistrationServiceFake()
    val failedMessageKafkaHandler = mockk<FailedMessageKafkaHandler>()
    val messageFilterService = MessageFilterService(
        payloadMessageService,
        signalMessageService,
        smtpTransportClient,
        eventRegistrationService,
        failedMessageKafkaHandler
    )

    @BeforeEach
    fun setUp() {
        clearAllMocks()
        coEvery { payloadMessageService.process(any(), any()) } returns Unit
        coEvery { signalMessageService.processSignal(any(), any()) } returns Unit
    }

    @Test
    fun `Not ebxml adds message to error queue`() {
        val message = this::class.java.classLoader
            .getResourceAsStream("signaltest/dokument.xml")

        val record = mockk<ReceiverRecord<String, ByteArray>>()

        every { record.key() } returns Uuid.random().toString()
        every { record.value() } returns message!!.readAllBytes()
        every { record.headers() } returns RecordHeaders()
        coEvery { failedMessageKafkaHandler.sendToRetryQueueIncoming(record, any(), any()) } returns Unit
        coEvery { failedMessageKafkaHandler.meterRegistry.incrementFirstFailure(any(), any(), any()) } returns Unit

        runBlocking {
            messageFilterService.filterMessage(record)
        }

        coVerify(exactly = 1) {
            failedMessageKafkaHandler.sendToRetryQueueIncoming(record, any(), null)
        }
        coVerify(exactly = 0) { failedMessageKafkaHandler.connectionErrorToRetryQueueIncoming(any(), any()) }
    }

    @Test
    fun `Payload connection failures go to the connection retry handler`() {
        every { failedMessageKafkaHandler.meterRegistry } returns SimpleMeterRegistry()
        coEvery { failedMessageKafkaHandler.connectionErrorToRetryQueueIncoming(any(), any()) } returns Unit

        val failures = listOf(ConnectException("Connection refused"), HttpRequestTimeoutException("http://smtp-transport", 15_000))
        for (failure in failures) {
            val requestId = Uuid.random()
            val record = payloadRecord(requestId)
            coEvery { smtpTransportClient.getPayload(requestId) } throws failure

            runBlocking { messageFilterService.filterMessage(record) }

            coVerify(exactly = 1) { failedMessageKafkaHandler.connectionErrorToRetryQueueIncoming(record, any()) }
            coVerify(exactly = 0) { failedMessageKafkaHandler.sendToRetryQueueIncoming(record, any(), any()) }
        }
    }

    @Test
    fun `Payload HTTP 503 goes to the connection retry handler`() {
        val record = payloadRecord(Uuid.random())
        every { failedMessageKafkaHandler.meterRegistry } returns SimpleMeterRegistry()
        coEvery { failedMessageKafkaHandler.connectionErrorToRetryQueueIncoming(record, any()) } returns Unit

        HttpClient(MockEngine { respond("Service unavailable", HttpStatusCode.ServiceUnavailable) }) {
            expectSuccess = true
        }.use { client ->
            val filter = MessageFilterService(
                payloadMessageService,
                signalMessageService,
                SmtpTransportClient { client },
                eventRegistrationService,
                failedMessageKafkaHandler
            )
            runBlocking { filter.filterMessage(record) }
        }

        coVerify(exactly = 1) { failedMessageKafkaHandler.connectionErrorToRetryQueueIncoming(record, any()) }
        coVerify(exactly = 0) { failedMessageKafkaHandler.sendToRetryQueueIncoming(record, any(), any()) }
    }

    @Test
    fun `Payload connection failure is retried below the limit`() {
        val requestId = Uuid.random()
        val record = payloadRecord(requestId, retryCount = MAX_RETRIES_FOR_CONNECTION_EXCEPTION - 1)
        every { failedMessageKafkaHandler.meterRegistry } returns SimpleMeterRegistry()
        coEvery { smtpTransportClient.getPayload(requestId) } throws ConnectException("Connection refused")
        coEvery { failedMessageKafkaHandler.connectionErrorToRetryQueueIncoming(record, any()) } returns Unit

        runBlocking { messageFilterService.filterMessage(record) }

        coVerify(exactly = 1) { failedMessageKafkaHandler.connectionErrorToRetryQueueIncoming(record, any()) }
    }

    @Test
    fun `Payload connection failure is given up at the limit`() {
        val requestId = Uuid.random()
        val record = payloadRecord(requestId, retryCount = MAX_RETRIES_FOR_CONNECTION_EXCEPTION)
        every { record.offset() } returns 0L
        every { failedMessageKafkaHandler.meterRegistry } returns SimpleMeterRegistry()
        coEvery { smtpTransportClient.getPayload(requestId) } throws ConnectException("Connection refused")

        runBlocking { messageFilterService.filterMessage(record) }

        coVerify(exactly = 0) { failedMessageKafkaHandler.connectionErrorToRetryQueueIncoming(any(), any()) }
        coVerify(exactly = 0) { failedMessageKafkaHandler.sendToRetryQueueIncoming(any(), any(), any()) }
    }

    private fun payloadRecord(requestId: Uuid, retryCount: Int = 0): ReceiverRecord<String, ByteArray> {
        val payloadMessage = checkNotNull(javaClass.classLoader.getResourceAsStream("signaltest/payloadmessage.xml"))
            .use { it.readBytes() }
        val headers = RecordHeaders().apply {
            if (retryCount > 0) add(RETRY_COUNT_HEADER, retryCount.toString().toByteArray())
        }
        return mockk<ReceiverRecord<String, ByteArray>>().also { record ->
            every { record.key() } returns requestId.toString()
            every { record.value() } returns payloadMessage
            every { record.headers() } returns headers
        }
    }

    @Test
    fun `Payload message processed as PayloadMessage`() {
        val message = this::class.java.classLoader
            .getResourceAsStream("signaltest/payloadmessage.xml")

        val record = mockk<ReceiverRecord<String, ByteArray>>()

        every { record.key() } returns Uuid.random().toString()
        every { record.value() } returns message!!.readAllBytes()
        every { record.topic() } returns "topic"
        every { record.headers() } returns RecordHeaders()
        coEvery { smtpTransportClient.getPayload(any()) } returns listOf(createAsyncPayload())

        runBlocking {
            messageFilterService.filterMessage(record)
        }

        coVerify(exactly = 1) {
            payloadMessageService.process(record, any())
        }
    }

    @Test
    fun `Payload message with forced retry header is processed with forceSkipDuplicateCheck true`() {
        val message = this::class.java.classLoader
            .getResourceAsStream("signaltest/payloadmessage.xml")

        val record = mockk<ReceiverRecord<String, ByteArray>>()
        val headers = RecordHeaders().add(RETRY_REASON, REASON_FORCED_RETRY.toByteArray())

        every { record.key() } returns Uuid.random().toString()
        every { record.value() } returns message!!.readAllBytes()
        every { record.topic() } returns "topic"
        every { record.headers() } returns headers
        coEvery { smtpTransportClient.getPayload(any()) } returns listOf(createAsyncPayload())
        coEvery { payloadMessageService.process(any(), any(), any()) } returns Unit

        runBlocking {
            messageFilterService.filterMessage(record)
        }

        coVerify(exactly = 1) {
            payloadMessageService.process(record, any(), true)
        }
    }

    @Test
    fun `Payload message without forced retry header is processed with forceSkipDuplicateCheck false`() {
        val message = this::class.java.classLoader
            .getResourceAsStream("signaltest/payloadmessage.xml")

        val record = mockk<ReceiverRecord<String, ByteArray>>()

        every { record.key() } returns Uuid.random().toString()
        every { record.value() } returns message!!.readAllBytes()
        every { record.topic() } returns "topic"
        every { record.headers() } returns RecordHeaders()
        coEvery { smtpTransportClient.getPayload(any()) } returns listOf(createAsyncPayload())
        coEvery { payloadMessageService.process(any(), any(), any()) } returns Unit

        runBlocking {
            messageFilterService.filterMessage(record)
        }

        coVerify(exactly = 1) {
            payloadMessageService.process(record, any(), false)
        }
    }

    @Test
    fun `Acknowledgment message processed as signal message`() {
        val message = this::class.java.classLoader
            .getResourceAsStream("signaltest/acknowledgment.xml")

        val record = mockk<ReceiverRecord<String, ByteArray>>()

        every { record.key() } returns Uuid.random().toString()
        every { record.value() } returns message!!.readAllBytes()
        every { record.topic() } returns "topic"
        every { record.headers() } returns RecordHeaders()

        runBlocking {
            messageFilterService.filterMessage(record)
        }

        coVerify(exactly = 1) {
            signalMessageService.processSignal(any(), any())
        }
    }
}

fun createAsyncPayload() = AsyncPayload(
    referenceId = Uuid.random(),
    contentId = Uuid.random().toString(),
    contentType = "text/xml",
    content = byteArrayOf()
)
