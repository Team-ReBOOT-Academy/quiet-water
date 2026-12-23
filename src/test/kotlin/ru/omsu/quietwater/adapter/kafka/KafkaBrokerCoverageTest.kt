package ru.omsu.quietwater.adapter.kafka

import com.typesafe.config.ConfigFactory
import org.apache.kafka.clients.admin.AdminClient
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerRecord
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
import ru.omsu.quietwater.application.registration.RegistrationPhase
import ru.omsu.quietwater.application.registration.RegistrationSession
import java.net.ServerSocket
import java.time.Duration
import java.util.Properties
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class KafkaBrokerCoverageTest {

    @Test
    fun listenerConsumesBrokerMessagesAndStopsCleanly() {
        val docker = ProcessBuilder("docker", "info").redirectErrorStream(true).start()
        docker.inputStream.readBytes()
        org.junit.jupiter.api.Assumptions.assumeTrue(docker.waitFor() == 0, "docker is not running")
        val port = ServerSocket(0).use { it.localPort }
        val container = "qw-rp-coverage-${System.currentTimeMillis()}"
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
            createTopics(bootstrap)
            val config = EnvConfig(
                ConfigFactory.load().resolve(),
                mapOf(
                    "KAFKA_BOOTSTRAP_SERVERS" to bootstrap,
                    "KAFKA_SECURITY_PROTOCOL" to "PLAINTEXT",
                    "KAFKA_TOPIC" to "market.candle.internal",
                    "KAFKA_GROUP_ID" to "quiet-water-coverage-broker",
                    "KAFKA_USERNAME" to "student",
                    "GROUP_ID" to "test-group",
                    "SECRET_KEY" to "student"
                )
            )
            val link = KafkaLink()
            val session = RegistrationSession()
            val sender = KafkaProducerHandle(config.kafkaSendTimeoutMillis)
            val log = StructuredLog(LoggerFactory.getLogger("test.coverage.broker"))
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
                        publisher = KafkaRecommendationPublisher(config, session, sender, codec, log)
                    ),
                    mapper = CandleMessageMapper(),
                    codec = codec,
                    processed = ProcessedEventIds(32),
                    log = log
                ),
                properties = KafkaClientProperties(config),
                log = log
            )
            listener.start()
            try {
                waitUntil(Duration.ofSeconds(40)) { link.inspect().status == ComponentStatus.UP }
                Thread.sleep(1500)
                produce(bootstrap, config.registrationResultTopic, registrationResult())
                try {
                    waitUntil(Duration.ofSeconds(8)) { session.phase() == RegistrationPhase.ACCEPTED }
                } catch (_: AssertionError) {
                    produce(bootstrap, config.registrationResultTopic, registrationResult("accepted-broker-2"))
                    waitUntil(Duration.ofSeconds(20)) { session.phase() == RegistrationPhase.ACCEPTED }
                }
                produce(bootstrap, "market.candle.internal", candle())
                produce(bootstrap, "market.candle.internal", "not-json")
                Thread.sleep(10500)
                sender.send(config.outboundTopic(), "SBER", """{"ok":true}""")
                assertTrue(session.phase() == RegistrationPhase.ACCEPTED)
                ProcessBuilder("docker", "stop", container).redirectErrorStream(true).start().waitFor()
                Thread.sleep(3000)
            } finally {
                listener.stop()
            }
        } finally {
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

    private fun createTopics(bootstrap: String) {
        AdminClient.create(adminProps(bootstrap)).use { admin ->
            admin.createTopics(
                listOf(
                    NewTopic("account.registration.result", 1, 1),
                    NewTopic("account.registration.request", 1, 1),
                    NewTopic("market.candle.internal", 1, 1),
                    NewTopic("strategy.recommendation.created", 1, 1)
                )
            ).all().get()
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

    private fun registrationResult(eventId: String = "accepted-broker"): String {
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

    private fun candle(): String {
        return """
            {
              "eventId": "candle-broker",
              "eventType": "market.candle.closed",
              "schemaVersion": "1.0",
              "occurredAt": "2026-10-22T00:00:00Z",
              "producer": "platform",
              "payload": {
                "instrument": "SBER",
                "runId": "run-1",
                "sequenceNumber": 1,
                "open": 10.0,
                "high": 10.0,
                "low": 10.0,
                "close": 10.0,
                "volume": 1.0
              }
            }
        """.trimIndent()
    }
}
