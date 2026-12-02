package no.nav.emottak.ebms.async.persistence

import no.nav.emottak.ebms.async.ebmsPostgres
import no.nav.emottak.ebms.async.persistence.repository.MessageReceivedRepository
import no.nav.emottak.ebms.async.persistence.table.MessageReceivedTable
import no.nav.emottak.ebms.async.processing.createPayloadMessage
import no.nav.emottak.ebms.async.testConfiguration
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.testcontainers.containers.PostgreSQLContainer
import java.time.Instant
import kotlin.uuid.Uuid

class MessageReceivedRepositoryTest {
    companion object {
        lateinit var messageReceivedRepository: MessageReceivedRepository
        lateinit var ebmsProviderDbContainer: PostgreSQLContainer<Nothing>
        lateinit var ebmsProviderDb: Database

        @JvmStatic
        @BeforeAll
        fun setup() {
            ebmsProviderDbContainer = ebmsPostgres()
            ebmsProviderDbContainer.start()
            ebmsProviderDb = Database(ebmsProviderDbContainer.testConfiguration())
            ebmsProviderDb.migrate(ebmsProviderDb.dataSource)
            messageReceivedRepository = MessageReceivedRepository(ebmsProviderDb)
        }

        @JvmStatic
        @AfterAll
        fun tearDown() {
            ebmsProviderDbContainer.stop()
        }
    }

    @Test
    fun `Message gets saved to database`() {
        val originalMessage = createPayloadMessage()
        val originalReferenceId = Uuid.parse(originalMessage.requestId)

        messageReceivedRepository.messageReceived(originalMessage)

        val messageReceived = messageReceivedRepository.getByReferenceId(originalReferenceId)

        Assertions.assertNotNull(messageReceived)
        Assertions.assertEquals(originalReferenceId, messageReceived!!.referenceId)
    }

    @Test
    fun `Saved message gets acknowledged`() {
        val originalMessage = createPayloadMessage()

        messageReceivedRepository.messageReceived(originalMessage)
        Assertions.assertFalse(messageReceivedRepository.isAcknowledged(originalMessage)!!)

        messageReceivedRepository.messageAcknowledged(originalMessage)
        Assertions.assertTrue(messageReceivedRepository.isAcknowledged(originalMessage)!!)
    }

    @Test
    fun `Repeated receipt and acknowledgment preserve the original receivedAt`() {
        val originalMessage = createPayloadMessage()
        val referenceId = Uuid.parse(originalMessage.requestId)
        val originalReceivedAt = Instant.parse("2020-01-01T00:00:00Z")

        messageReceivedRepository.messageReceived(originalMessage)
        transaction(ebmsProviderDb.db) {
            MessageReceivedTable.update({ MessageReceivedTable.referenceId eq referenceId }) {
                it[receivedAt] = originalReceivedAt
            }
        }

        messageReceivedRepository.messageReceived(originalMessage)
        val receivedMessage = messageReceivedRepository.getByReferenceId(referenceId)!!
        Assertions.assertEquals(originalReceivedAt, receivedMessage.receivedAt)
        Assertions.assertFalse(receivedMessage.acknowledged)

        messageReceivedRepository.messageAcknowledged(originalMessage)
        val acknowledgedMessage = messageReceivedRepository.getByReferenceId(referenceId)!!
        Assertions.assertEquals(originalReceivedAt, acknowledgedMessage.receivedAt)
        Assertions.assertTrue(acknowledgedMessage.acknowledged)
    }

    @Test
    fun `Repeated receipt of the same request preserves successful acknowledgment`() {
        val originalMessage = createPayloadMessage()
        val referenceId = Uuid.parse(originalMessage.requestId)

        messageReceivedRepository.messageReceived(originalMessage)
        Assertions.assertFalse(messageReceivedRepository.isAcknowledged(originalMessage))

        messageReceivedRepository.messageAcknowledged(originalMessage)
        val acknowledgedMessage = messageReceivedRepository.getByReferenceId(referenceId)!!

        repeat(2) {
            messageReceivedRepository.messageReceived(originalMessage)

            val retriedMessage = messageReceivedRepository.getByReferenceId(referenceId)!!
            Assertions.assertTrue(retriedMessage.acknowledged)
            Assertions.assertTrue(messageReceivedRepository.isAcknowledged(originalMessage))
            Assertions.assertEquals(acknowledgedMessage.receivedAt, retriedMessage.receivedAt)
        }
    }

    @Test
    fun `Any acknowledged delivery marks matching deliveries as acknowledged despite failed retries`() {
        repeat(3) { acknowledgedIndex ->
            val originalMessage = createPayloadMessage()
            val deliveries = List(3) { originalMessage.copy(requestId = Uuid.random().toString()) }

            deliveries.forEach { messageReceivedRepository.messageReceived(it) }
            deliveries.forEach { Assertions.assertFalse(messageReceivedRepository.isAcknowledged(it)!!) }

            messageReceivedRepository.messageAcknowledged(deliveries[acknowledgedIndex])

            deliveries.forEach { Assertions.assertTrue(messageReceivedRepository.isAcknowledged(it)!!) }

            deliveries.filterIndexed { index, _ -> index != acknowledgedIndex }.forEach {
                messageReceivedRepository.messageReceived(it)
            }

            deliveries.forEach { Assertions.assertTrue(messageReceivedRepository.isAcknowledged(it)!!) }
        }
    }

    @Test
    fun `Acknowledged deliveries must match conversation message and CPA IDs`() {
        val originalMessage = createPayloadMessage()
        messageReceivedRepository.messageReceived(originalMessage)

        listOf(
            originalMessage.copy(requestId = Uuid.random().toString(), conversationId = Uuid.random().toString()),
            originalMessage.copy(requestId = Uuid.random().toString(), messageId = Uuid.random().toString()),
            originalMessage.copy(requestId = Uuid.random().toString(), cpaId = "other-cpa")
        ).forEach { messageReceivedRepository.messageAcknowledged(it) }

        Assertions.assertFalse(messageReceivedRepository.isAcknowledged(originalMessage)!!)
    }

    @Test
    fun `Get new incoming message returns null`() {
        val originalMessage = createPayloadMessage()

        val messageReceivedByReference = messageReceivedRepository.getByReferenceId(Uuid.parse(originalMessage.requestId))
        Assertions.assertNull(messageReceivedByReference)

        Assertions.assertFalse(messageReceivedRepository.isAcknowledged(originalMessage))
    }
}
