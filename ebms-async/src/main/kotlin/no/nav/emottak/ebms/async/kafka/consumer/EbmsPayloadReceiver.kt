package no.nav.emottak.ebms.async.kafka.consumer

import io.github.nomisRev.kafka.receiver.AutoOffsetReset
import io.github.nomisRev.kafka.receiver.KafkaReceiver
import io.github.nomisRev.kafka.receiver.ReceiverSettings
import no.nav.emottak.ebms.async.configuration.NormalReceiverProcessing
import no.nav.emottak.ebms.async.configuration.config
import no.nav.emottak.ebms.async.configuration.toProperties
import no.nav.emottak.ebms.async.log
import no.nav.emottak.ebms.async.processing.MessageFilterService
import no.nav.emottak.utils.config.Kafka
import org.apache.kafka.common.serialization.ByteArrayDeserializer
import org.apache.kafka.common.serialization.StringDeserializer
import kotlin.time.Duration.Companion.seconds

suspend fun startPayloadReceiver(
    topic: String,
    kafka: Kafka,
    messageFilterService: MessageFilterService,
    processing: NormalReceiverProcessing = config().normalReceiverProcessing
) {
    log.info("Starting payload message receiver on topic $topic")
    val receiverSettings: ReceiverSettings<String, ByteArray> =
        ReceiverSettings(
            bootstrapServers = kafka.bootstrapServers,
            keyDeserializer = StringDeserializer(),
            valueDeserializer = ByteArrayDeserializer(),
            groupId = kafka.groupId,
            autoOffsetReset = AutoOffsetReset.Latest,
            pollTimeout = 10.seconds,
            properties = kafka.toProperties()
        )

    KafkaReceiver(receiverSettings)
        .receive(topic)
        .recoverConsumerRebalances()
        .processConcurrently(processing, messageFilterService::filterMessage) { record, failure ->
            if (!config().kafkaErrorQueue.active) throw failure
            messageFilterService.failedMessageKafkaHandler.sendToRetryQueueIncoming(
                record,
                "Normal receiver fallback: ${failure.javaClass.simpleName}"
            )
        }
}
