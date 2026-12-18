package no.nav.emottak.ebms.async.util

import io.github.nomisRev.kafka.receiver.ReceiverRecord
import no.nav.emottak.ebms.async.configuration.ErrorRetryPolicy
import no.nav.emottak.ebms.async.kafka.consumer.retryCount
import java.time.LocalDateTime
import kotlin.time.toJavaDuration

internal fun getNextRetryTime(record: ReceiverRecord<String, ByteArray>, policy: ErrorRetryPolicy): String {
    val nextInterval = policy.nextInterval(record.retryCount())
    return LocalDateTime.now().plus(nextInterval.toJavaDuration()).toString()
}
