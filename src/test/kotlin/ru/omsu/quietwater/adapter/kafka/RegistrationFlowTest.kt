package ru.omsu.quietwater.adapter.kafka

import com.typesafe.config.ConfigFactory
import org.slf4j.LoggerFactory
import ru.omsu.quietwater.adapter.config.EnvConfig
import ru.omsu.quietwater.adapter.kafka.inbound.IncomingEventHandler
import ru.omsu.quietwater.adapter.kafka.outbound.KafkaRecommendationPublisher
import ru.omsu.quietwater.adapter.kafka.outbound.RequestRegistration
import ru.omsu.quietwater.adapter.logging.StructuredLog
import ru.omsu.quietwater.adapter.persistence.InMemoryInstrumentWindowStore
import ru.omsu.quietwater.application.candle.ProcessClosedCandle
import ru.omsu.quietwater.application.port.outbound.OutboundSender
import ru.omsu.quietwater.application.registration.RegistrationPhase
import ru.omsu.quietwater.application.registration.RegistrationSession
import java.time.Instant
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RegistrationFlowTest {

    @Test
    fun startupRequestUsesStableIdsAndDoesNotContainBrokerPassword() {
        val fixture = fixture()
        fixture.registration.sendIfNeeded()

        assertEquals(1, fixture.sender.sent.size)
        val sent = fixture.sender.sent.single()
        assertEquals("account.registration.request", sent.topic)
        assertEquals("quiet-water", sent.key)
        val body = sent.value
        assertTrue(body.contains("account.registration.request"))
        assertTrue(body.contains("\"accountId\":\"llnightll\""))
        assertTrue(body.contains("\"accountName\":\"Quiet Water\""))
        assertTrue(body.contains("\"groupId\":\"test-group\""))
        assertTrue(body.contains("\"strategyId\":\"quiet-water\""))
        assertTrue(body.contains("\"strategyName\":\"Quiet Water\""))
        assertTrue(body.contains("\"serviceName\":\"quiet-water\""))
        assertTrue(body.contains("\"secretKey\":\"student\""))
        assertTrue(body.contains("\"causationId\":null"))
        assertFalse(body.contains("studentId"))
        assertFalse(body.contains("test-secret"))
    }

    @Test
    fun duplicateCandleEventIsPublishedOnce() {
        val fixture = fixture()
        fixture.handler.handle(candleEvent(eventId = "candle-1"))
        fixture.handler.handle(candleEvent(eventId = "candle-1"))
        fixture.handler.handle(acceptedEvent(accountName = "Quiet Water"))

        assertEquals(1, fixture.sender.sent.size)
        assertTrue(fixture.sender.sent.single().value.contains("candle-1"))
    }

    @Test
    fun acceptedRegistrationPublishesBufferedCandle() {
        val fixture = fixture()
        fixture.handler.handle(candleEvent(eventId = "candle-1"))
        assertTrue(fixture.sender.sent.isEmpty())

        fixture.handler.handle(acceptedEvent(accountName = "Quiet Water"))

        assertEquals(1, fixture.sender.sent.size)
        val body = fixture.sender.sent.single().value
        assertTrue(body.contains("strategy.recommendation.created"))
        assertTrue(body.contains("HOLD"))
        assertTrue(body.contains("candle-1"))
        assertTrue(body.contains("\"secretKey\":\"student\""))
        assertFalse(body.contains("sek"))
        assertFalse(body.contains("test-secret"))
        assertEquals(RegistrationPhase.ACCEPTED, fixture.session.phase())
    }

    @Test
    fun foreignAcceptanceDoesNotOpenOurSession() {
        val fixture = fixture()
        fixture.handler.handle(foreignResult())

        assertEquals(RegistrationPhase.PENDING, fixture.session.phase())
        assertTrue(fixture.sender.sent.isEmpty())
    }

    @Test
    fun rejectionKeepsReasonAndDoesNotPublish() {
        val fixture = fixture()
        fixture.handler.handle(candleEvent(eventId = "candle-2"))
        fixture.handler.handle(rejectedEvent("unknown student"))

        assertTrue(fixture.sender.sent.isEmpty())
        assertEquals(RegistrationPhase.REJECTED, fixture.session.phase())
        assertEquals("unknown student", fixture.session.rejectionReason())
    }

    private fun fixture(): Fixture {
        val config = EnvConfig(
            config = ConfigFactory.load().resolve(),
            environment = mapOf(
                "KAFKA_BOOTSTRAP_SERVERS" to "localhost:9093",
                "KAFKA_USERNAME" to "student",
                "KAFKA_PASSWORD" to "test-secret",
                "KAFKA_TOPIC" to "market.candle.internal",
                "KAFKA_GROUP_ID" to "quiet-water-test",
                "GROUP_ID" to "test-group"
            )
        )
        val log = StructuredLog(LoggerFactory.getLogger("test.registration"))
        val codec = PlatformEventCodec()
        val session = RegistrationSession()
        val sender = RecordingSender()
        val publisher = KafkaRecommendationPublisher(
            config = config,
            session = session,
            sender = sender,
            codec = codec,
            log = log,
            ids = { "recommendation-1" },
            clock = { Instant.parse("2026-10-22T00:00:00Z") }
        )
        val handler = IncomingEventHandler(
            config = config,
            session = session,
            processClosedCandle = ProcessClosedCandle(
                store = InMemoryInstrumentWindowStore(maxCandlesPerInstrument = 32),
                strategy = config.intradayStrategy(),
                publisher = publisher
            ),
            mapper = CandleMessageMapper(),
            codec = codec,
            processed = ProcessedEventIds(capacity = 100),
            log = log
        )
        val registration = RequestRegistration(
            config = config,
            session = session,
            sender = sender,
            codec = codec,
            log = log,
            ids = { "registration-1" },
            clock = { Instant.parse("2026-10-22T00:00:00Z") }
        )
        return Fixture(session, sender, handler, registration)
    }

    private fun candleEvent(eventId: String): String {
        return """
            {
              "eventId": "$eventId",
              "eventType": "market.candle.closed",
              "schemaVersion": "1.0",
              "occurredAt": "2026-10-22T00:00:01Z",
              "producer": "platform",
              "payload": {
                "ticker": "SBER",
                "runId": "run-1",
                "sequenceNumber": 1,
                "open": 10.0,
                "high": 11.0,
                "low": 9.0,
                "close": 10.5
              }
            }
        """.trimIndent()
    }

    private fun acceptedEvent(accountName: String): String {
        return """
            {
              "eventId": "accepted-1",
              "eventType": "account.registration.result",
              "schemaVersion": "1.0",
              "occurredAt": "2026-10-22T00:00:02Z",
              "correlationId": "registration-1",
              "causationId": "registration-1",
              "producer": "platform",
              "payload": {
                "secretKey": "student",
                "accountId": "llnightll",
                "accountName": "$accountName",
                "groupId": "test-group",
                "strategyId": "quiet-water",
                "serviceName": "quiet-water",
                "status": "REGISTERED",
                "reason": "Account service has been registered."
              }
            }
        """.trimIndent()
    }

    private fun foreignResult(): String {
        return """
            {
              "eventId": "foreign-1",
              "eventType": "account.registration.result",
              "schemaVersion": "1.0",
              "occurredAt": "2026-10-22T00:00:02Z",
              "correlationId": "other-request",
              "causationId": "other-request",
              "producer": "platform",
              "payload": {
                "secretKey": "other-key",
                "accountId": "other-account",
                "accountName": "Другой студент",
                "status": "REGISTERED"
              }
            }
        """.trimIndent()
    }

    private fun rejectedEvent(reason: String): String {
        return """
            {
              "eventId": "rejected-1",
              "eventType": "account.registration.result",
              "schemaVersion": "1.0",
              "occurredAt": "2026-10-22T00:00:02Z",
              "correlationId": "registration-1",
              "causationId": "registration-1",
              "producer": "platform",
              "payload": {
                "secretKey": "student",
                "accountId": "llnightll",
                "accountName": "Quiet Water",
                "status": "REJECTED",
                "reason": "$reason"
              }
            }
        """.trimIndent()
    }

    private class RecordingSender : OutboundSender {
        val sent = mutableListOf<Sent>()

        override fun send(topic: String, key: String, value: String) {
            sent += Sent(topic, key, value)
        }
    }

    private data class Sent(val topic: String, val key: String, val value: String)

    private data class Fixture(
        val session: RegistrationSession,
        val sender: RecordingSender,
        val handler: IncomingEventHandler,
        val registration: RequestRegistration
    )
}
