package no.nav.emottak.ebms.async.kafka

import io.github.nomisRev.kafka.receiver.Offset
import io.github.nomisRev.kafka.receiver.ReceiverRecord
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.nav.emottak.ebms.async.configuration.NormalReceiverProcessing
import no.nav.emottak.ebms.async.kafka.consumer.processConcurrently
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.common.TopicPartition
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ConcurrentRecordProcessingTest {
    @Test
    fun `four records run concurrently but acknowledgements cannot cross unfinished work`() = runBlocking {
        withTimeout(5.seconds) {
            val acknowledged = ConcurrentLinkedQueue<Long>()
            val started = ConcurrentLinkedQueue<Long>()
            val laterCompleted = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val completed = AtomicInteger()
            val records = (0L..7L).map { record(it) { acknowledged.add(it) } }
            val job = async {
                records.asFlow().processConcurrently(NormalReceiverProcessing(), { record ->
                    started.add(record.offset())
                    if (record.offset() == 0L) {
                        release.await()
                    } else if (completed.incrementAndGet() == 3) laterCompleted.complete(Unit)
                }) { _, _ -> error("Must not retry successful work") }
            }
            laterCompleted.await()
            assertEquals(setOf(0L, 1L, 2L, 3L), started.toSet())
            assertTrue(acknowledged.isEmpty())
            release.complete(Unit)
            job.await()
            assertEquals((0L..7L).toList(), acknowledged.toList())
        }
    }

    @Test
    fun `single record completes and acknowledges without waiting for a full batch`() = runBlocking {
        withTimeout(5.seconds) {
            val acknowledged = CompletableDeferred<Unit>()
            val job = launch {
                flow {
                    emit(record(0) { acknowledged.complete(Unit) })
                    awaitCancellation()
                }.processConcurrently(NormalReceiverProcessing(), {}) { _, _ -> error("Must not retry") }
            }
            try {
                acknowledged.await()
            } finally {
                job.cancelAndJoin()
            }
        }
    }

    @Test
    fun `timeout awaits cancellation then publishes retry before acknowledging`() = runBlocking {
        val events = ConcurrentLinkedQueue<String>()
        val records = listOf(record(0) { events.add("ack-$it") }, record(1) { events.add("ack-$it") })
        records.asFlow().processConcurrently(NormalReceiverProcessing(2, 100.milliseconds), { record ->
            if (record.offset() == 0L) {
                try {
                    awaitCancellation()
                } finally {
                    events.add("cancelled")
                }
            }
        }) { record, _ -> events.add("retry-${record.offset()}") }
        assertEquals(listOf("cancelled", "retry-0", "ack-0", "ack-1"), events.toList())
    }

    @Test
    fun `failed retry publication leaves the failed record and later offsets unacknowledged`() = runBlocking {
        val acknowledged = ConcurrentLinkedQueue<Long>()
        val records = listOf(record(0) { acknowledged.add(it) }, record(1) { acknowledged.add(it) })
        assertFailsWith<IllegalStateException> {
            records.asFlow().processConcurrently(NormalReceiverProcessing(2), { record ->
                if (record.offset() == 0L) error("Processing failed")
            }) { _, _ -> error("Retry broker unavailable") }
        }
        assertTrue(acknowledged.isEmpty())
    }

    @Test
    fun `shutdown cancels in-flight work without retrying or acknowledging it`() = runBlocking {
        withTimeout(5.seconds) {
            val entered = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val job = launch {
                listOf(record(0) { error("Must not acknowledge cancelled work") }).asFlow()
                    .processConcurrently(NormalReceiverProcessing(), {
                        entered.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            cancelled.complete(Unit)
                        }
                    }) { _, _ -> error("Shutdown must not publish retry") }
            }
            entered.await()
            job.cancelAndJoin()
            assertTrue(cancelled.isCompleted)
        }
    }

    private fun record(offset: Long, acknowledge: suspend (Long) -> Unit) = ReceiverRecord(
        ConsumerRecord("normal", 0, offset, "key-$offset", byteArrayOf(1)),
        object : Offset {
            override val offset = offset
            override val topicPartition = TopicPartition("normal", 0)
            override suspend fun acknowledge() = acknowledge(offset)
            override suspend fun commit() = error("Only acknowledgements belong to record processing")
        }
    )
}
