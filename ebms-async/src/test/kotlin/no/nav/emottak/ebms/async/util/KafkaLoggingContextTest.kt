package no.nav.emottak.ebms.async.util

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.slf4j.MDCContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import no.nav.emottak.ebms.async.kafka.consumer.RETRY_COUNT_HEADER
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.junit.jupiter.api.Test
import org.slf4j.MDC
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class KafkaLoggingContextTest {
    @Test
    fun `record context survives suspension and dispatcher changes while preserving existing fields`() = runBlocking {
        withContext(MDCContext(mapOf("request_id" to "request-1"))) {
            val record = record("retry-topic").apply {
                headers().add(RETRY_COUNT_HEADER, "1".toByteArray())
                headers().add(RETRY_COUNT_HEADER, "2".toByteArray())
            }
            withKafkaLoggingContext(record, isRetry = true) {
                yield()
                withContext(Dispatchers.IO) {
                    assertEquals(
                        mapOf("request_id" to "request-1", "kafka_topic" to "retry-topic", "is_retry" to "true", "retryCount" to "2"),
                        MDC.getCopyOfContextMap()
                    )
                }
            }
            assertEquals(mapOf("request_id" to "request-1"), MDC.getCopyOfContextMap())
        }
    }

    @Test
    fun `retry context is restored after failure and does not leak into normal processing`() = runBlocking {
        withContext(MDCContext(emptyMap())) {
            assertFailsWith<IllegalStateException> {
                withKafkaLoggingContext(record("retry-topic"), isRetry = true) {
                    yield()
                    error("Processing failed")
                }
            }
            assertEquals(emptyMap(), MDC.getCopyOfContextMap().orEmpty())
            withKafkaLoggingContext(record("normal-topic"), isRetry = false) {
                assertEquals("normal-topic", MDC.get("kafka_topic"))
                assertEquals("false", MDC.get("is_retry"))
                assertNull(MDC.get(RETRY_COUNT_HEADER))
            }
            assertEquals(emptyMap(), MDC.getCopyOfContextMap().orEmpty())
        }
    }

    @Test
    fun `record without retry count does not inherit count from outer context`() = runBlocking {
        withContext(MDCContext(mapOf(RETRY_COUNT_HEADER to "3"))) {
            withKafkaLoggingContext(record("normal-topic"), isRetry = false) {
                assertNull(MDC.get(RETRY_COUNT_HEADER))
            }
            assertEquals("3", MDC.get(RETRY_COUNT_HEADER))
        }
    }

    @Test
    fun `concurrent normal and retry processing keep separate contexts`() = runBlocking {
        val retryStarted = CompletableDeferred<Unit>()
        val normalStarted = CompletableDeferred<Unit>()
        listOf(
            async {
                withKafkaLoggingContext(record("retry-topic"), isRetry = true) {
                    retryStarted.complete(Unit)
                    normalStarted.await()
                    assertEquals("retry-topic", MDC.get("kafka_topic"))
                    assertEquals("true", MDC.get("is_retry"))
                }
            },
            async {
                withKafkaLoggingContext(record("normal-topic"), isRetry = false) {
                    normalStarted.complete(Unit)
                    retryStarted.await()
                    assertEquals("normal-topic", MDC.get("kafka_topic"))
                    assertEquals("false", MDC.get("is_retry"))
                }
            }
        ).awaitAll()
        Unit
    }

    private fun record(topic: String) = ConsumerRecord(topic, 0, 0L, "key", byteArrayOf(1))
}
