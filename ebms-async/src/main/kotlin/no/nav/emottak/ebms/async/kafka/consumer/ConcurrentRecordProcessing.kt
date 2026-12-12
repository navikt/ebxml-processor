package no.nav.emottak.ebms.async.kafka.consumer

import io.github.nomisRev.kafka.receiver.ReceiverRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import no.nav.emottak.ebms.async.configuration.NormalReceiverProcessing
import no.nav.emottak.ebms.async.log

internal suspend fun Flow<ReceiverRecord<String, ByteArray>>.processConcurrently(
    settings: NormalReceiverProcessing,
    processor: suspend (ReceiverRecord<String, ByteArray>) -> Unit,
    retry: suspend (ReceiverRecord<String, ByteArray>, Exception) -> Unit
) = coroutineScope {
    val slots = Semaphore(settings.concurrency)
    map { record ->
        slots.acquire()
        record to async(Dispatchers.IO) {
            try {
                withTimeout(settings.processingTimeout) {
                    processor(record)
                    currentCoroutineContext().ensureActive()
                }
            } catch (e: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                log.warn("Processing deadline exceeded for {} partition {} offset {}; forwarding to retry", record.topic(), record.partition(), record.offset(), e)
                retry(record, e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                log.error("Unhandled processing failure for {} partition {} offset {}; forwarding to retry", record.topic(), record.partition(), record.offset(), e)
                retry(record, e)
            }
        }
    }.buffer(settings.concurrency).collect { (record, work) ->
        work.await()
        currentCoroutineContext().ensureActive()
        // Acknowledge in delivery order, never past unfinished work in a partition.
        record.offset.acknowledge()
        slots.release()
    }
}
