package ru.omsu.quietwater.adapter.kafka

import com.typesafe.config.ConfigFactory
import org.apache.kafka.clients.admin.AdminClient
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.KafkaException
import org.slf4j.LoggerFactory
import ru.omsu.quietwater.adapter.config.EnvConfig
import ru.omsu.quietwater.adapter.health.KafkaLink
import ru.omsu.quietwater.adapter.kafka.inbound.IncomingEventHandler
import ru.omsu.quietwater.adapter.kafka.inbound.KafkaCandleListener
import ru.omsu.quietwater.adapter.kafka.outbound.KafkaRecommendationPublisher
import ru.omsu.quietwater.adapter.kafka.outbound.RequestRegistration
import ru.omsu.quietwater.adapter.logging.StructuredLog
import ru.omsu.quietwater.adapter.persistence.InMemoryInstrumentWindowStore
import ru.omsu.quietwater.application.candle.ProcessClosedCandle
import ru.omsu.quietwater.application.port.outbound.ComponentStatus
import ru.omsu.quietwater.application.port.outbound.RunStateStore
import ru.omsu.quietwater.application.port.outbound.RunStateWork
import ru.omsu.quietwater.application.port.outbound.StateNotSaved
import ru.omsu.quietwater.application.registration.RegistrationPhase
import ru.omsu.quietwater.application.registration.RegistrationSession
import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.recommendation.Recommendation
import ru.omsu.quietwater.domain.strategy.StoredPosition
import java.net.ServerSocket
import java.time.Duration
import java.util.Properties
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class KafkaListenerErrorCoverageTest {

    @Test
    fun listenerReconnectsAfterStoreAndBrokerErrors() {
        assumeDocker()
        withRedpanda { bootstrap, container ->
            createTopics(bootstrap, includeRegistrationResult = true)
            val config = brokerConfig(bootstrap, "quiet-water-coverage-errors")
            val failure = AtomicReference<Exception>(StateNotSaved(IllegalStateException("db-down")))
            val session = RegistrationSession()
            val link = KafkaLink()
            val sender = KafkaProducerHandle(config.kafkaSendTimeoutMillis)
            val log = StructuredLog(LoggerFactory.getLogger("test.coverage.listener.errors"))
            val codec = PlatformEventCodec()
            val listener = KafkaCandleListener(
                config = config,
                link = link,
                producerHandle = sender,
                requestRegistration = RequestRegistration(config, session, sender, codec, log),
                handler = IncomingEventHandler(
                    config = config,
                    session = session,
                    processClosedCandle = ProcessClosedCandle(
                        store = InMemoryInstrumentWindowStore(16),
                        strategy = config.intradayStrategy(),
                        publisher = KafkaRecommendationPublisher(config, session, sender, codec, log),
                        runState = ThrowingStore(failure)
                    ),
                    mapper = CandleMessageMapper(),
                    codec = codec,
                    processed = ProcessedEventIds(32),
                    log = log
                ),
                properties = KafkaClientProperties(config),
                log = log
            )
            produce(bootstrap, "market.candle.internal", candle("early-candle", 1))
            produce(bootstrap, config.registrationResultTopic, registrationResult("early-registration"))
            listener.start()
            try {
                waitUntil(Duration.ofSeconds(40)) { link.inspect().status == ComponentStatus.UP }
                wakeupRunningConsumer(listener)
                waitUntil(Duration.ofSeconds(20)) { link.inspect().status == ComponentStatus.DOWN }
                waitUntil(Duration.ofSeconds(40)) { link.inspect().status == ComponentStatus.UP }
                Thread.sleep(1500)
                produce(bootstrap, config.registrationResultTopic, registrationResult("accepted-errors"))
                waitUntil(Duration.ofSeconds(20)) { session.phase() == RegistrationPhase.ACCEPTED }
                Thread.sleep(1500)
                failure.set(KafkaException("broker-flake"))
                produce(bootstrap, "market.candle.internal", candle("kafka-candle", 3))
                waitUntil(Duration.ofSeconds(20)) { link.inspect().status == ComponentStatus.DOWN }
                val worker = Thread.getAllStackTraces().keys.first { it.name == KafkaCandleListener.THREAD_NAME }
                worker.interrupt()
                Thread.sleep(1500)
            } finally {
                listener.stop()
            }

            producerHandleCoversTimeoutInterruptAndExecution(bootstrap, container)
        }
    }

    @Test
    fun listenerStartsWhenRegistrationTopicIsMissing() {
        assumeDocker()
        withRedpanda { bootstrap, _ ->
            createTopics(bootstrap, includeRegistrationResult = false)
            val config = EnvConfig(
                ConfigFactory.load().resolve(),
                mapOf(
                    "KAFKA_BOOTSTRAP_SERVERS" to bootstrap,
                    "KAFKA_SECURITY_PROTOCOL" to "PLAINTEXT",
                    "KAFKA_TOPIC" to "market.candle.internal",
                    "KAFKA_GROUP_ID" to "quiet-water-coverage-missing-topic",
                    "KAFKA_REGISTRATION_RESULT_TOPIC" to "missing.registration.result",
                    "KAFKA_USERNAME" to "student",
                    "GROUP_ID" to "test-group",
                    "SECRET_KEY" to "student"
                )
            )
            val link = KafkaLink()
            val session = RegistrationSession()
            val sender = KafkaProducerHandle(config.kafkaSendTimeoutMillis)
            val log = StructuredLog(LoggerFactory.getLogger("test.coverage.listener.missing"))
            val codec = PlatformEventCodec()
            val listener = KafkaCandleListener(
                config = config,
                link = link,
                producerHandle = sender,
                requestRegistration = RequestRegistration(config, session, sender, codec, log),
                handler = IncomingEventHandler(
                    config = config,
                    session = session,
                    processClosedCandle = ProcessClosedCandle(
                        store = InMemoryInstrumentWindowStore(8),
                        strategy = config.intradayStrategy(),
                        publisher = KafkaRecommendationPublisher(config, session, sender, codec, log)
                    ),
                    mapper = CandleMessageMapper(),
                    codec = codec,
                    processed = ProcessedEventIds(8),
                    log = log
                ),
                properties = KafkaClientProperties(config),
                log = log,
                sleeper = { }
            )
            listener.start()
            try {
                Thread.sleep(4000)
            } finally {
                listener.stop()
            }
        }
    }

    private fun producerHandleCoversTimeoutInterruptAndExecution(bootstrap: String, container: String) {
        val properties = Properties()
        properties["bootstrap.servers"] = bootstrap
        properties["key.serializer"] = "org.apache.kafka.common.serialization.StringSerializer"
        properties["value.serializer"] = "org.apache.kafka.common.serialization.StringSerializer"
        properties["acks"] = "all"
        val producer = KafkaProducer<String, String>(properties)
        try {
            val ready = KafkaProducerHandle(sendTimeoutMillis = 5_000)
            ready.attach(producer)
            ready.send("market.candle.internal", "SBER", """{"ok":true}""")

            ProcessBuilder("docker", "pause", container).redirectErrorStream(true).start().waitFor()
            val timed = KafkaProducerHandle(sendTimeoutMillis = 400)
            timed.attach(producer)
            assertFailsWith<Exception> { timed.send("market.candle.internal", "SBER", """{"late":true}""") }
            ProcessBuilder("docker", "unpause", container).redirectErrorStream(true).start().waitFor()
            waitUntilBrokerAccepts(bootstrap)

            val interruptHandle = KafkaProducerHandle(sendTimeoutMillis = 8_000)
            interruptHandle.attach(producer)
            ProcessBuilder("docker", "pause", container).redirectErrorStream(true).start().waitFor()
            val senderThread = Thread {
                try {
                    interruptHandle.send("market.candle.internal", "SBER", """{"interrupt":true}""")
                } catch (_: Exception) {
                }
            }
            senderThread.start()
            Thread.sleep(200)
            senderThread.interrupt()
            senderThread.join(5_000)
            ProcessBuilder("docker", "unpause", container).redirectErrorStream(true).start().waitFor()
            waitUntilBrokerAccepts(bootstrap)

            producer.close(Duration.ofMillis(200))
            val closed = KafkaProducerHandle(sendTimeoutMillis = 1_000)
            closed.attach(producer)
            assertFailsWith<Exception> { closed.send("market.candle.internal", "SBER", """{"closed":true}""") }
        } finally {
            try {
                producer.close(Duration.ofMillis(200))
            } catch (_: Exception) {
            }
            ProcessBuilder("docker", "unpause", container).redirectErrorStream(true).start().waitFor()
        }
    }

    private fun wakeupRunningConsumer(listener: KafkaCandleListener) {
        val field = KafkaCandleListener::class.java.getDeclaredField("consumer")
        field.isAccessible = true
        val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (System.nanoTime() < deadline) {
            val consumer = field.get(listener) as? org.apache.kafka.clients.consumer.KafkaConsumer<*, *>
            if (consumer != null) {
                consumer.wakeup()
                return
            }
            Thread.sleep(100)
        }
        error("kafka consumer is not attached")
    }

    private fun brokerConfig(bootstrap: String, group: String): EnvConfig {
        return EnvConfig(
            ConfigFactory.load().resolve(),
            mapOf(
                "KAFKA_BOOTSTRAP_SERVERS" to bootstrap,
                "KAFKA_SECURITY_PROTOCOL" to "PLAINTEXT",
                "KAFKA_TOPIC" to "market.candle.internal",
                "KAFKA_GROUP_ID" to group,
                "KAFKA_USERNAME" to "student",
                "GROUP_ID" to "test-group",
                "SECRET_KEY" to "student"
            )
        )
    }

    private fun assumeDocker() {
        val docker = ProcessBuilder("docker", "info").redirectErrorStream(true).start()
        docker.inputStream.readBytes()
        org.junit.jupiter.api.Assumptions.assumeTrue(docker.waitFor() == 0, "docker is not running")
    }

    private fun withRedpanda(body: (String, String) -> Unit) {
        val port = ServerSocket(0).use { it.localPort }
        val container = "qw-rp-errors-${System.currentTimeMillis()}"
        val started = ProcessBuilder(
            "docker", "run", "-d", "--name", container,
            "-p", "127.0.0.1:$port:9092",
            "docker.redpanda.com/redpandadata/redpanda:v24.3.6",
            "redpanda", "start",
            "--overprovisioned",
            "--smp", "1",
            "--memory", "512M",
            "--reserve-memory", "0M",
            "--node-id", "0",
            "--check=false",
            "--kafka-addr", "PLAINTEXT://0.0.0.0:9092",
            "--advertise-kafka-addr", "PLAINTEXT://127.0.0.1:$port"
        ).redirectErrorStream(true).start()
        val dockerOutput = started.inputStream.readBytes().decodeToString()
        assertEquals(0, started.waitFor(), dockerOutput)
        try {
            val bootstrap = "127.0.0.1:$port"
            waitUntilBrokerAccepts(bootstrap)
            body(bootstrap, container)
        } finally {
            ProcessBuilder("docker", "unpause", container).redirectErrorStream(true).start().waitFor()
            ProcessBuilder("docker", "rm", "-f", container).redirectErrorStream(true).start().waitFor()
        }
    }

    private fun waitUntilBrokerAccepts(bootstrap: String) {
        val deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos()
        var last: Exception? = null
        while (System.nanoTime() < deadline) {
            try {
                AdminClient.create(adminProps(bootstrap)).use { admin ->
                    admin.describeCluster().clusterId().get()
                }
                return
            } catch (error: Exception) {
                last = error
                Thread.sleep(400)
            }
        }
        throw last ?: IllegalStateException(bootstrap)
    }

    private fun createTopics(bootstrap: String, includeRegistrationResult: Boolean) {
        AdminClient.create(adminProps(bootstrap)).use { admin ->
            val topics = mutableListOf(
                NewTopic("account.registration.request", 1, 1),
                NewTopic("market.candle.internal", 1, 1),
                NewTopic("strategy.recommendation.created", 1, 1)
            )
            if (includeRegistrationResult) {
                topics += NewTopic("account.registration.result", 1, 1)
            }
            admin.createTopics(topics).all().get()
        }
    }

    private fun produce(bootstrap: String, topic: String, value: String) {
        val properties = Properties()
        properties["bootstrap.servers"] = bootstrap
        properties["key.serializer"] = "org.apache.kafka.common.serialization.StringSerializer"
        properties["value.serializer"] = "org.apache.kafka.common.serialization.StringSerializer"
        KafkaProducer<String, String>(properties).use { producer ->
            producer.send(ProducerRecord(topic, "SBER", value)).get()
        }
    }

    private fun adminProps(bootstrap: String): Properties {
        val properties = Properties()
        properties["bootstrap.servers"] = bootstrap
        return properties
    }

    private fun waitUntil(timeout: Duration, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (System.nanoTime() < deadline) {
            if (condition()) {
                return
            }
            Thread.sleep(200)
        }
        assertTrue(condition())
    }

    private fun registrationResult(eventId: String): String {
        return """
            {
              "eventId": "$eventId",
              "eventType": "account.registration.result",
              "schemaVersion": "1.0",
              "occurredAt": "2026-10-22T00:00:00Z",
              "correlationId": "registration-1",
              "producer": "platform",
              "payload": {
                "secretKey": "student",
                "accountId": "llnightll",
                "accountName": "Quiet Water",
                "groupId": "test-group",
                "strategyId": "quiet-water",
                "serviceName": "quiet-water",
                "status": "REGISTERED"
              }
            }
        """.trimIndent()
    }

    private fun candle(eventId: String, sequence: Long): String {
        return """
            {
              "eventId": "$eventId",
              "eventType": "market.candle.closed",
              "schemaVersion": "1.0",
              "occurredAt": "2026-10-22T00:00:00Z",
              "producer": "platform",
              "payload": {
                "instrument": "SBER",
                "runId": "run-1",
                "sequenceNumber": $sequence,
                "open": 10.0,
                "high": 10.0,
                "low": 10.0,
                "close": 10.0,
                "volume": 1.0
              }
            }
        """.trimIndent()
    }

    private class ThrowingStore(
        private val failure: AtomicReference<Exception>
    ) : RunStateStore {
        override fun findBySource(sourceEventId: String): Recommendation? = null
        override fun candles(): List<Candle> = emptyList()
        override fun positions(): List<StoredPosition> = emptyList()
        override fun journals(): Map<String, Map<String, List<Double>>> = emptyMap()
        override fun exits(): Map<String, Set<String>> = emptyMap()
        override fun lastSequence(runId: String, instrument: String): Long? = null
        override fun unpublished(): List<Recommendation> = emptyList()
        override fun markPublished(sourceEventId: String) = Unit
        override fun ping(): Boolean = true
        override fun <T> transaction(body: (RunStateWork) -> T): T {
            throw failure.get()
        }
    }
}
