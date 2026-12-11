package ru.omsu.quietwater.adapter.kafka.inbound

import org.apache.kafka.clients.consumer.CloseOptions
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.common.KafkaException
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.errors.WakeupException
import ru.omsu.quietwater.adapter.config.EnvConfig
import ru.omsu.quietwater.adapter.health.KafkaLink
import ru.omsu.quietwater.adapter.kafka.BrokerTemporarilyUnavailable
import ru.omsu.quietwater.adapter.kafka.KafkaClientProperties
import ru.omsu.quietwater.adapter.kafka.KafkaProducerHandle
import ru.omsu.quietwater.adapter.kafka.outbound.RequestRegistration
import ru.omsu.quietwater.adapter.logging.StructuredLog
import ru.omsu.quietwater.application.port.inbound.CandleListener
import ru.omsu.quietwater.application.port.outbound.StateNotSaved
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean

class KafkaCandleListener(
    private val config: EnvConfig,
    private val link: KafkaLink,
    private val producerHandle: KafkaProducerHandle,
    private val requestRegistration: RequestRegistration,
    private val handler: IncomingEventHandler,
    private val properties: KafkaClientProperties,
    private val log: StructuredLog,
    private val sleeper: (Long) -> Unit = Thread::sleep
) : CandleListener {

    private val running = AtomicBoolean(false)

    @Volatile
    private var consumer: KafkaConsumer<String, String>? = null

    @Volatile
    private var worker: Thread? = null

    override fun start() {
        if (!config.isKafkaConfigured()) {
            link.markNotConfigured(config.kafkaUnconfiguredDetails)
            log.info("kafka.skipped", mapOf("reason" to config.kafkaUnconfiguredDetails))
            return
        }
        if (!running.compareAndSet(false, true)) {
            return
        }
        link.markUnavailable(config.kafkaUnavailableDetails)
        val thread = Thread(this::runLoop, THREAD_NAME)
        worker = thread
        thread.start()
    }

    override fun stop() {
        running.set(false)
        consumer?.wakeup()
        worker?.join(config.shutdownTimeoutMillis)
        worker = null
    }

    private fun runLoop() {
        var delay = config.kafkaReconnectInitialMillis
        while (running.get()) {
            var currentConsumer: KafkaConsumer<String, String>? = null
            var currentProducer: KafkaProducer<String, String>? = null
            try {
                currentConsumer = KafkaConsumer(properties.consumer())
                currentProducer = KafkaProducer(properties.producer())
                consumer = currentConsumer
                producerHandle.attach(currentProducer)
                currentConsumer.subscribe(config.inboundTopics())
                waitForAssignment(currentConsumer)
                seekRegistrationToTail(currentConsumer)
                requestRegistration.sendIfNeeded()
                delay = config.kafkaReconnectInitialMillis
                pollUntilStopped(currentConsumer)
            } catch (error: WakeupException) {
                if (running.get()) {
                    reportUnavailable(error)
                }
            } catch (error: Exception) {
                if (error is StateNotSaved) {
                    log.warn(
                        "state.not.saved",
                        mapOf("reason" to (error.cause?.javaClass?.simpleName ?: error.javaClass.simpleName))
                    )
                } else {
                    reportUnavailable(error)
                }
                if (error is InterruptedException) {
                    Thread.currentThread().interrupt()
                    running.set(false)
                }
            } finally {
                producerHandle.detach()
                consumer = null
                closeQuietly(currentConsumer)
                closeQuietly(currentProducer)
            }
            if (running.get()) {
                sleeper(delay)
                delay = (delay * 2).coerceAtMost(config.kafkaReconnectMaxMillis)
            }
        }
    }

    private fun reportUnavailable(error: Exception) {
        link.markUnavailable(config.kafkaUnavailableDetails)
        log.warn(
            "broker.unavailable",
            mapOf("reason" to log.safeReason(error, config.kafkaPassword)),
            error
        )
    }

    private fun waitForAssignment(currentConsumer: KafkaConsumer<String, String>) {
        while (running.get() && currentConsumer.assignment().isEmpty()) {
            val records = currentConsumer.poll(Duration.ofMillis(config.kafkaPollMillis))
            link.markUp(config.kafkaUpDetails)
            for (record in records) {
                if (record.topic() == config.registrationResultTopic) {
                    continue
                }
                deliver(currentConsumer, record)
            }
        }
    }

    private fun seekRegistrationToTail(currentConsumer: KafkaConsumer<String, String>) {
        val partitions = currentConsumer.assignment().filter { it.topic() == config.registrationResultTopic }
        if (partitions.isEmpty()) {
            return
        }
        // seekToEnd сдвигается только на следующем poll и перескакивает ответ, который платформа пишет сразу после запроса.
        val ends = currentConsumer.endOffsets(partitions)
        for (partition in partitions) {
            currentConsumer.seek(partition, ends.getValue(partition))
        }
    }

    private fun pollUntilStopped(currentConsumer: KafkaConsumer<String, String>) {
        var nextRegistrationAttempt = System.currentTimeMillis() + REGISTRATION_RETRY_MILLIS
        while (running.get()) {
            val now = System.currentTimeMillis()
            if (now >= nextRegistrationAttempt) {
                requestRegistration.sendIfNeeded()
                nextRegistrationAttempt = now + REGISTRATION_RETRY_MILLIS
            }
            val records = currentConsumer.poll(Duration.ofMillis(config.kafkaPollMillis))
            link.markUp(config.kafkaUpDetails)
            for (record in records) {
                deliver(currentConsumer, record)
            }
        }
    }

    private fun deliver(
        currentConsumer: KafkaConsumer<String, String>,
        record: ConsumerRecord<String, String>
    ) {
        try {
            handler.handle(record.value())
            commit(currentConsumer, record.topic(), record.partition(), record.offset())
        } catch (error: Exception) {
            if (recordDelivery(error, running.get()) == RecordDelivery.RETRY) {
                throw error
            }
            log.warn(
                "message.skipped",
                mapOf(
                    "reason" to log.safeReason(error, config.kafkaPassword),
                    "topic" to record.topic(),
                    "offset" to record.offset().toString()
                )
            )
            commit(currentConsumer, record.topic(), record.partition(), record.offset())
        }
    }

    private fun commit(
        currentConsumer: KafkaConsumer<String, String>,
        topic: String,
        partition: Int,
        offset: Long
    ) {
        currentConsumer.commitSync(
            mapOf(TopicPartition(topic, partition) to OffsetAndMetadata(offset + 1))
        )
    }

    private fun closeQuietly(closeable: AutoCloseable?) {
        try {
            when (closeable) {
                is KafkaConsumer<*, *> -> {
                    closeable.close(CloseOptions.timeout(Duration.ofMillis(config.kafkaCloseMillis)))
                }

                is KafkaProducer<*, *> -> {
                    closeable.close(Duration.ofMillis(config.kafkaCloseMillis))
                }

                else -> {
                    closeable?.close()
                }
            }
        } catch (error: Exception) {
            log.warn(
                "kafka.close",
                mapOf("reason" to log.safeReason(error, config.kafkaPassword))
            )
        }
    }

    companion object {
        const val THREAD_NAME: String = "quiet-water-kafka"
        private const val REGISTRATION_RETRY_MILLIS: Long = 10_000
    }
}

internal enum class RecordDelivery {
    COMMIT,
    RETRY,
    SKIP
}

internal fun recordDelivery(error: Throwable?, stillRunning: Boolean): RecordDelivery {
    if (error == null) {
        return RecordDelivery.COMMIT
    }
    if (
        !stillRunning ||
        error is BrokerTemporarilyUnavailable ||
        error is KafkaException ||
        error is StateNotSaved
    ) {
        return RecordDelivery.RETRY
    }
    return RecordDelivery.SKIP
}
