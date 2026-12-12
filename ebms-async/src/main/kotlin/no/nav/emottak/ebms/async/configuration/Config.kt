package no.nav.emottak.ebms.async.configuration

import no.nav.emottak.util.KeyStoreConfiguration
import no.nav.emottak.utils.config.EventLogging
import no.nav.emottak.utils.config.Kafka
import no.nav.emottak.utils.config.toProperties
import no.nav.emottak.utils.environment.getEnvVar
import org.apache.kafka.clients.CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG
import org.apache.kafka.clients.CommonClientConfigs.SECURITY_PROTOCOL_CONFIG
import org.apache.kafka.common.config.SslConfigs.SSL_KEYSTORE_LOCATION_CONFIG
import org.apache.kafka.common.config.SslConfigs.SSL_KEYSTORE_PASSWORD_CONFIG
import org.apache.kafka.common.config.SslConfigs.SSL_KEYSTORE_TYPE_CONFIG
import org.apache.kafka.common.config.SslConfigs.SSL_TRUSTSTORE_LOCATION_CONFIG
import org.apache.kafka.common.config.SslConfigs.SSL_TRUSTSTORE_PASSWORD_CONFIG
import org.apache.kafka.common.config.SslConfigs.SSL_TRUSTSTORE_TYPE_CONFIG
import java.time.LocalTime
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

data class Config(
    val kafka: Kafka,
    val eventLogging: EventLogging,
    val kafkaSignalReceiver: KafkaSignalReceiver,
    val kafkaSignalProducer: KafkaSignalProducer,
    val kafkaPayloadReceiver: KafkaPayloadReceiver,
    val kafkaPayloadProducer: KafkaPayloadProducer,
    val kafkaEbmsInPayloadProducer: KafkaEbmsInPayloadProducer,
    val kafkaErrorQueue: KafkaErrorQueue,
    val kafkaErrorQueueOut: KafkaErrorQueueOut,
    val kafkaEbmsOutPayloadReceiver: KafkaEbmsOutPayloadReceiver,
    val signering: List<KeyStoreConfiguration>,
    val errorRetryPolicyIncoming: ErrorRetryPolicy,
    val errorRetryPolicyOutgoing: ErrorRetryPolicy,
    val messageResendPolicy: MessageResendPolicy,
    val cleanupPayloadsJob: CleanupPayloadsJob,
    val normalReceiverProcessing: NormalReceiverProcessing = NormalReceiverProcessing()
)

data class NormalReceiverProcessing(
    val concurrency: Int = 4,
    val processingTimeout: Duration = 180.seconds
) {
    init {
        require(concurrency > 0) { "Normal receiver concurrency must be positive" }
        require(processingTimeout.isPositive() && processingTimeout.isFinite()) { "Normal receiver timeout must be positive and finite" }
    }
}

data class MessageResendPolicy(
    val startupDelay: Duration,
    val processInterval: Duration, // Reading/processing starts every X seconds
    val resendInterval: Duration, // Minutes to wait for Ack before resending
    val maxResends: Int // Max number of resends
)

data class ErrorRetryPolicy(
    val startupDelay: Duration,
    val processInterval: Duration,
    val maxMessagesToProcess: Int,
    val retryIntervals: List<Duration>,
    val retriesPerInterval: List<Int>,
    val maxRetries: Int
    // If retriesPerInterval is e.g. [3, 3, 23] and retryIntervalsMinutes is [5m, 15m, 1h, 24h],
    // then the first 3 retries occurs 5/10/15 minutes after first failure, the next 3 retries 30/45/60 minutes after first failure,
    // the next 23 retries 2-24 hours after first failure, and any retries after that will occur every 24 hours after the previous retry.
) {
    fun nextInterval(retriesPerformed: Int): Duration {
        var intervalIndex = findIntervalIndex(retriesPerformed)
        if (intervalIndex > retryIntervals.lastIndex) {
            intervalIndex = retryIntervals.lastIndex
        }
        return retryIntervals[intervalIndex]
    }

    private fun findIntervalIndex(retriesPerformed: Int): Int {
        var i = 0
        var limit = 0
        while (i < retriesPerInterval.size) {
            limit = limit + retriesPerInterval[i]
            if (retriesPerformed < limit) return i
            i++
        }
        return retryIntervals.size
    }
}

data class CleanupPayloadsJob(
    val enabled: Boolean,
    val fixedInterval: Duration,
    val startAtTime: StartAtTime,
    val keepPayloadsDays: KeepDays,
    val batchSize: BatchSize
)

@JvmInline
value class StartAtTime(val value: LocalTime)

@JvmInline
value class KeepDays(val value: Int)

@JvmInline
value class BatchSize(val value: Long)

fun Kafka.toProperties() =
    toProperties()
        .apply {
            put(BOOTSTRAP_SERVERS_CONFIG, bootstrapServers)
            if (getEnvVar("NAIS_CLUSTER_NAME", "local") == "local") {
                remove(SECURITY_PROTOCOL_CONFIG, securityProtocol.value)
                remove(SSL_KEYSTORE_TYPE_CONFIG, keystoreType.value)
                remove(SSL_KEYSTORE_LOCATION_CONFIG, keystoreLocation.value)
                remove(SSL_KEYSTORE_PASSWORD_CONFIG, keystorePassword.value)
                remove(SSL_TRUSTSTORE_TYPE_CONFIG, truststoreType.value)
                remove(SSL_TRUSTSTORE_LOCATION_CONFIG, truststoreLocation.value)
                remove(SSL_TRUSTSTORE_PASSWORD_CONFIG, truststorePassword.value)
            }
        }
