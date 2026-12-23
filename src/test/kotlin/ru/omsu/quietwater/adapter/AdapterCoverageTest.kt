package ru.omsu.quietwater.adapter

import com.typesafe.config.ConfigFactory
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.slf4j.LoggerFactory
import ru.omsu.quietwater.adapter.config.EnvConfig
import ru.omsu.quietwater.adapter.config.LocalEnvFile
import ru.omsu.quietwater.adapter.health.CompositeHealthProbe
import ru.omsu.quietwater.adapter.health.KafkaHealthProbe
import ru.omsu.quietwater.adapter.health.KafkaLink
import ru.omsu.quietwater.adapter.kafka.BrokerTemporarilyUnavailable
import ru.omsu.quietwater.adapter.kafka.CandleEventValidator
import ru.omsu.quietwater.adapter.kafka.CandleMessageMapper
import ru.omsu.quietwater.adapter.kafka.KafkaClientProperties
import ru.omsu.quietwater.adapter.kafka.KafkaProducerHandle
import ru.omsu.quietwater.adapter.kafka.PlatformEventCodec
import ru.omsu.quietwater.adapter.kafka.ProcessedEventIds
import ru.omsu.quietwater.adapter.kafka.dto.CandlePayloadDto
import ru.omsu.quietwater.adapter.kafka.dto.EventEnvelopeDto
import ru.omsu.quietwater.adapter.kafka.dto.RecommendationPayloadDto
import ru.omsu.quietwater.adapter.kafka.dto.RegistrationRequestPayload
import ru.omsu.quietwater.adapter.kafka.dto.RegistrationResultPayload
import ru.omsu.quietwater.adapter.kafka.inbound.IncomingEventHandler
import ru.omsu.quietwater.adapter.kafka.inbound.KafkaCandleListener
import ru.omsu.quietwater.adapter.kafka.inbound.UnreadableEvent
import ru.omsu.quietwater.adapter.kafka.inbound.recordDelivery
import ru.omsu.quietwater.adapter.kafka.inbound.RecordDelivery
import ru.omsu.quietwater.adapter.kafka.outbound.KafkaRecommendationPublisher
import ru.omsu.quietwater.adapter.kafka.outbound.RequestRegistration
import ru.omsu.quietwater.adapter.logging.StructuredLog
import ru.omsu.quietwater.adapter.persistence.DatabaseRuntime
import ru.omsu.quietwater.adapter.persistence.InMemoryInstrumentWindowStore
import ru.omsu.quietwater.adapter.persistence.InMemoryRunState
import ru.omsu.quietwater.application.candle.ProcessClosedCandle
import ru.omsu.quietwater.application.port.outbound.ComponentStatus
import ru.omsu.quietwater.application.port.outbound.HealthProbe
import ru.omsu.quietwater.application.port.outbound.OutboundSender
import ru.omsu.quietwater.application.port.outbound.ProbeResult
import ru.omsu.quietwater.application.port.outbound.StateNotSaved
import ru.omsu.quietwater.application.registration.RegistrationPhase
import ru.omsu.quietwater.application.registration.RegistrationSession
import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.candle.Instrument
import ru.omsu.quietwater.domain.recommendation.Recommendation
import ru.omsu.quietwater.domain.signal.Signal
import java.nio.file.Files
import java.time.Instant
import org.apache.kafka.common.KafkaException
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdapterCoverageTest {

    @Test
    fun envConfigReadsPlaintextSecretAndTopics() {
        val plaintext = config(
            "KAFKA_BOOTSTRAP_SERVERS" to "localhost:9092",
            "KAFKA_SECURITY_PROTOCOL" to "PLAINTEXT",
            "KAFKA_TOPIC" to " market.candle.internal ",
            "SECRET_KEY" to "from-secret",
            "KAFKA_OUTBOUND_TOPIC" to "custom.out",
            "T" to "0.4"
        )
        assertTrue(plaintext.isKafkaConfigured())
        assertEquals("from-secret", plaintext.registrationSecretKey)
        assertEquals(listOf("account.registration.result", "market.candle.internal"), plaintext.inboundTopics())
        assertEquals("custom.out", plaintext.outboundTopic())
        assertEquals(0.4, plaintext.walkForwardParameters.passThreshold)
        assertFalse(plaintext.isDatabaseConfigured())

        val sasl = config(
            "KAFKA_BOOTSTRAP_SERVERS" to "localhost:9092",
            "KAFKA_USERNAME" to "student",
            "KAFKA_PASSWORD" to "secret"
        )
        assertTrue(sasl.isKafkaConfigured())
        assertEquals("student", sasl.registrationSecretKey)
        assertFalse(config("KAFKA_BOOTSTRAP_SERVERS" to " ").isKafkaConfigured())
        assertTrue(EnvConfig.load().serviceName.isNotBlank())
        plaintext.intradayStrategy(minResolved = 4, trendFilter = true)
    }

    @Test
    fun localEnvFileSkipsEmptyKeysAndUnquotes() {
        val path = Files.createTempFile("quiet-water-env", ".env")
        Files.writeString(
            path,
            """
            =novalue
            QUOTED="a=b"
            PLAIN=plain
            """.trimIndent()
        )
        val values = LocalEnvFile(path).read()
        assertEquals("a=b", values["QUOTED"])
        assertEquals("plain", values["PLAIN"])
        assertNull(values[""])
        Files.deleteIfExists(path)
    }

    @Test
    fun healthProbesReportKafkaAndCompositeState() {
        val link = KafkaLink()
        link.markNotConfigured("broker is not configured")
        link.markUnavailable("broker is temporarily unavailable")
        link.markUp("broker connection is up")
        val kafka = KafkaHealthProbe(link)
        assertEquals("kafka", kafka.componentName)
        assertEquals(ComponentStatus.UP, kafka.inspect().status)

        val down = object : HealthProbe {
            override val componentName: String = "database"
            override fun inspect(): ProbeResult = ProbeResult(ComponentStatus.DOWN, "database is not configured")
        }
        val mixed = CompositeHealthProbe(listOf(kafka, down)).inspect()
        assertEquals(ComponentStatus.DOWN, mixed.status)
        assertTrue(mixed.details.contains("database is not configured"))
        val up = CompositeHealthProbe(listOf(kafka)).inspect()
        assertEquals(ComponentStatus.UP, up.status)
        assertEquals("composite", CompositeHealthProbe(emptyList()).componentName)
    }

    @Test
    fun structuredLogMasksSecretsAndFallsBackToClassName() {
        val log = StructuredLog(LoggerFactory.getLogger("test.coverage"))
        log.info("coverage.info")
        log.warn("coverage.warn", mapOf("k" to "v"), IllegalStateException("token-secret"))
        log.warn("coverage.warn", error = RuntimeException())
        assertEquals("plain", log.safeReason(IllegalStateException("plain"), null))
        assertEquals("plain", log.safeReason(IllegalStateException("plain"), " "))
        assertEquals("*** leaked", log.safeReason(IllegalStateException("token-secret leaked"), "token-secret"))
        assertEquals("IllegalStateException", log.safeReason(IllegalStateException(), null))
    }

    @Test
    fun databaseRuntimeWithoutUrlStaysDown() {
        val database = DatabaseRuntime(config())
        assertFalse(database.migrate())
        assertEquals(ComponentStatus.DOWN, database.inspect().status)
        assertNull(database.store)
        database.close()
    }

    @Test
    fun memoryStoresCoverPingReplaceAndUnpublishedMark() {
        val state = InMemoryRunState()
        assertTrue(state.ping())
        state.markPublished("missing")
        assertTrue(state.unpublished().isEmpty())

        val store = InMemoryInstrumentWindowStore(maxCandlesPerInstrument = 4)
        val instrument = Instrument("SBER")
        store.replace("run", instrument, emptyList())
        assertTrue(store.window("run", instrument).isEmpty())
        store.replace("run", instrument, listOf(candle()))
        assertEquals(1, store.window("run", instrument).size)
    }

    @Test
    fun kafkaHelpersCoverDetachedProducerAndDeliveryPolicy() {
        val handle = KafkaProducerHandle(sendTimeoutMillis = 10)
        handle.detach()
        assertFailsWith<BrokerTemporarilyUnavailable> { handle.send("topic", "key", "value") }
        assertEquals(RecordDelivery.COMMIT, recordDelivery(null, stillRunning = true))
        assertEquals(RecordDelivery.RETRY, recordDelivery(IllegalStateException("x"), stillRunning = false))
        assertEquals(RecordDelivery.RETRY, recordDelivery(BrokerTemporarilyUnavailable("x"), stillRunning = true))
        assertEquals(RecordDelivery.RETRY, recordDelivery(KafkaException("x"), stillRunning = true))
        assertEquals(RecordDelivery.RETRY, recordDelivery(StateNotSaved(IllegalStateException("db")), stillRunning = true))
        assertEquals(RecordDelivery.SKIP, recordDelivery(IllegalArgumentException("bad"), stillRunning = true))
    }

    @Test
    fun listenerSkipsMissingBrokerAndStopsCleanly() {
        val skipped = listener(config())
        skipped.start()
        skipped.stop()

        val live = listener(
            config(
                "KAFKA_BOOTSTRAP_SERVERS" to "127.0.0.1:1",
                "KAFKA_SECURITY_PROTOCOL" to "PLAINTEXT",
                "KAFKA_TOPIC" to "market.candle.internal",
                "KAFKA_GROUP_ID" to "quiet-water-coverage"
            ),
            sleeper = { }
        )
        live.start()
        live.start()
        Thread.sleep(2500)
        live.stop()
    }

    @Test
    fun handlerCoversRejectionFallbackAddressingAndIgnoredEvents() {
        val fixture = handlerFixture()
        fixture.handler.handle(registrationRequest())
        fixture.handler.handle(candle("buffered"))
        fixture.handler.handle(rejectedWithoutReason())
        assertEquals(RegistrationPhase.REJECTED, fixture.session.phase())
        assertEquals(fixture.config.registrationRejectedFallback, fixture.session.rejectionReason())

        val byAccount = handlerFixture()
        byAccount.handler.handle(result(eventId = "by-account", accountId = "llnightll", secretKey = "other"))
        assertEquals(RegistrationPhase.ACCEPTED, byAccount.session.phase())

        val byName = handlerFixture()
        byName.handler.handle(result(eventId = "by-name", accountName = "Quiet Water", secretKey = "other", accountId = "other"))
        assertEquals(RegistrationPhase.ACCEPTED, byName.session.phase())

        val byStrategy = handlerFixture()
        byStrategy.handler.handle(
            result(
                eventId = "by-strategy",
                secretKey = "other",
                accountId = "other",
                accountName = "other",
                strategyId = "quiet-water",
                serviceName = "quiet-water"
            )
        )
        assertEquals(RegistrationPhase.ACCEPTED, byStrategy.session.phase())

        val owned = handlerFixture()
        owned.session.noteRequest("owned-1")
        owned.handler.handle(result(eventId = "owned-result", correlationId = "owned-1", secretKey = "other", accountId = "other"))
        assertEquals(RegistrationPhase.ACCEPTED, owned.session.phase())

        val missing = handlerFixture(environment = mapOf("GROUP_ID" to " "))
        missing.handler.handle(
            result(
                eventId = "missing-group",
                accountId = " ",
                groupId = " ",
                secretKey = "student"
            )
        )
        assertEquals(RegistrationPhase.REJECTED, missing.session.phase())

        val broken = handlerFixture()
        assertFailsWith<UnreadableEvent> { broken.handler.handle(result(eventId = "bad-payload", payload = "[]")) }
        broken.handler.handle(
            """
            {
              "eventId": "unknown-1",
              "eventType": "something.else",
              "schemaVersion": "1.0",
              "occurredAt": "2026-10-22T00:00:00Z",
              "producer": "platform",
              "payload": {}
            }
            """.trimIndent()
        )
    }

    @Test
    fun publisherWithholdsUntilAcceptedAndFillsEmptyEventId() {
        val config = config(
            "KAFKA_USERNAME" to "student",
            "GROUP_ID" to "test-group"
        )
        val session = RegistrationSession()
        val sender = RecordingSender()
        val publisher = KafkaRecommendationPublisher(
            config = config,
            session = session,
            sender = sender,
            codec = PlatformEventCodec(),
            log = StructuredLog(LoggerFactory.getLogger("test.coverage.publisher")),
            ids = { "generated-id" },
            clock = { Instant.parse("2026-10-22T00:00:00Z") }
        )
        val recommendation = recommendation(eventId = "")
        assertFalse(publisher.publish(recommendation))
        session.reject("no")
        assertFalse(publisher.publish(recommendation))
        session.accept(
            ru.omsu.quietwater.application.registration.RegistrationCredentials("llnightll", "test-group", "student")
        )
        assertTrue(publisher.publish(recommendation))
        assertTrue(sender.sent.single().contains("generated-id"))

        val registration = RequestRegistration(
            config = config,
            session = session,
            sender = sender,
            codec = PlatformEventCodec(),
            log = StructuredLog(LoggerFactory.getLogger("test.coverage.registration"))
        )
        registration.sendIfNeeded()
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun codecValidatorAndMapperCoverAlternatePayloadShapes() {
        val codec = PlatformEventCodec()
        val millis = codec.decode(
            """
            {
              "eventId": "time-1",
              "eventType": "market.candle.closed",
              "schemaVersion": "1.0",
              "occurredAt": 1710000000000,
              "producer": "platform",
              "payload": {}
            }
            """.trimIndent()
        )
        assertTrue(millis.occurredAt.contains("T"))
        val seconds = codec.decode(
            """
            {
              "eventId": "time-2",
              "eventType": "market.candle.closed",
              "schemaVersion": "1.0",
              "occurredAt": 1710000000,
              "producer": "platform",
              "payload": {}
            }
            """.trimIndent()
        )
        assertTrue(seconds.occurredAt.contains("T"))
        val arrayTime = codec.decode(
            """
            {
              "eventId": "time-3",
              "eventType": "market.candle.closed",
              "schemaVersion": "1.0",
              "occurredAt": [1],
              "producer": "platform",
              "payload": {}
            }
            """.trimIndent()
        )
        assertTrue(arrayTime.occurredAt.isNotBlank())

        val config = config()
        val validator = CandleEventValidator(config)
        val blank = EventEnvelopeDto(
            eventId = " ",
            eventType = "other",
            schemaVersion = "1.0",
            occurredAt = " ",
            producer = " ",
            payload = JsonNull
        )
        val problems = validator.problems(blank)
        assertTrue(problems.contains(CandleEventValidator.FIELD_EVENT_ID))
        assertTrue(problems.contains(CandleEventValidator.FIELD_PAYLOAD))

        val mapper = CandleMessageMapper()
        assertNull(mapper.map(blank.copy(payload = JsonPrimitive("nope"))))
        assertNull(mapper.map(blank.copy(eventId = " ", payload = candlePayload())))
        val mapped = mapper.map(
            blank.copy(
                eventId = "candle-1",
                correlationId = "  ",
                payload = candlePayload(instrument = JsonObject(mapOf("ticker" to JsonPrimitive("SBER"))))
            )
        )
        assertEquals("SBER", mapped?.candle?.instrument?.key)
        assertNull(mapped?.correlationId)
        assertNull(
            mapper.map(
                blank.copy(
                    eventId = "candle-2",
                    payload = candlePayload(instrument = JsonPrimitive(15))
                )
            )
        )
    }

    @Test
    fun processedIdsDropOldestAndIgnoreRepeats() {
        val ids = ProcessedEventIds(capacity = 1)
        ids.remember("a")
        ids.remember("a")
        ids.remember("b")
        assertFalse(ids.alreadySeen("a"))
        assertTrue(ids.alreadySeen("b"))
    }

    @Test
    fun dtoEqualityCoversNullableRegistrationFields() {
        val left = RegistrationResultPayload(secretKey = "a", reason = null)
        val right = left.copy(reason = "no")
        assertFalse(left == right)
        assertEquals(left, left.copy())
        left.hashCode()
        left.toString()
        RegistrationRequestPayload("k", "a", "n", "g", "s", "sn", "svc", "d").copy(accountId = "b")
        CandlePayloadDto("SBER", "run", 1, 1.0, 1.0, 1.0, 1.0).copy(volume = 2.0)
        RecommendationPayloadDto(
            "id", "src", "run", "k", "s", "a", "g", "SBER", 1, "HOLD", 0.0, 0, "OK", "hold", 1
        ).copy(signal = "BUY")
        EventEnvelopeDto("e", "t", "1.0", "now", producer = "p", payload = JsonObject(emptyMap())).copy(correlationId = "c")
    }

    private fun listener(config: EnvConfig, sleeper: (Long) -> Unit = Thread::sleep): KafkaCandleListener {
        val log = StructuredLog(LoggerFactory.getLogger("test.coverage.listener"))
        val codec = PlatformEventCodec()
        val session = RegistrationSession()
        val sender = KafkaProducerHandle(config.kafkaSendTimeoutMillis)
        return KafkaCandleListener(
            config = config,
            link = KafkaLink(),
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
                processed = ProcessedEventIds(16),
                log = log
            ),
            properties = KafkaClientProperties(config),
            log = log,
            sleeper = sleeper
        )
    }

    private fun handlerFixture(environment: Map<String, String> = emptyMap()): HandlerFixture {
        val config = config(
            "KAFKA_USERNAME" to "student",
            "GROUP_ID" to "test-group",
            *environment.map { it.key to it.value }.toTypedArray()
        )
        val log = StructuredLog(LoggerFactory.getLogger("test.coverage.handler"))
        val codec = PlatformEventCodec()
        val session = RegistrationSession()
        val sender = RecordingSender()
        val handler = IncomingEventHandler(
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
        )
        return HandlerFixture(config, session, handler)
    }

    private fun config(vararg pairs: Pair<String, String>): EnvConfig {
        return EnvConfig(ConfigFactory.load().resolve(), pairs.toMap())
    }

    private fun candlePayload(instrument: kotlinx.serialization.json.JsonElement = JsonPrimitive("SBER")): JsonObject {
        return JsonObject(
            mapOf(
                "instrument" to instrument,
                "runId" to JsonPrimitive("run-1"),
                "sequenceNumber" to JsonPrimitive(1),
                "open" to JsonPrimitive(10.0),
                "high" to JsonPrimitive(10.0),
                "low" to JsonPrimitive(10.0),
                "close" to JsonPrimitive(10.0)
            )
        )
    }

    private fun candle(eventId: String): String {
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

    private fun registrationRequest(): String {
        return """
            {
              "eventId": "request-1",
              "eventType": "account.registration.request",
              "schemaVersion": "1.0",
              "occurredAt": "2026-10-22T00:00:00Z",
              "producer": "quiet-water",
              "payload": {}
            }
        """.trimIndent()
    }

    private fun rejectedWithoutReason(): String {
        return """
            {
              "eventId": "rejected-empty",
              "eventType": "account.registration.result",
              "schemaVersion": "1.0",
              "occurredAt": "2026-10-22T00:00:00Z",
              "correlationId": "registration-1",
              "producer": "platform",
              "payload": {
                "secretKey": "student",
                "accountId": "llnightll",
                "status": "REJECTED",
                "reason": "  "
              }
            }
        """.trimIndent()
    }

    private fun result(
        eventId: String,
        secretKey: String = "student",
        accountId: String = "llnightll",
        accountName: String = "Quiet Water",
        groupId: String = "test-group",
        strategyId: String = "quiet-water",
        serviceName: String = "quiet-water",
        correlationId: String = "registration-1",
        payload: String? = null
    ): String {
        val body = payload ?: """
            {
              "secretKey": "$secretKey",
              "accountId": "$accountId",
              "accountName": "$accountName",
              "groupId": "$groupId",
              "strategyId": "$strategyId",
              "serviceName": "$serviceName",
              "status": "REGISTERED"
            }
        """.trimIndent()
        return """
            {
              "eventId": "$eventId",
              "eventType": "account.registration.result",
              "schemaVersion": "1.0",
              "occurredAt": "2026-10-22T00:00:00Z",
              "correlationId": "$correlationId",
              "causationId": "$correlationId",
              "producer": "platform",
              "payload": $body
            }
        """.trimIndent()
    }

    private fun recommendation(eventId: String): Recommendation {
        return Recommendation(
            sourceEventId = "evt-1",
            correlationId = "run-1",
            instrument = Instrument("SBER"),
            runId = "run-1",
            sequenceNumber = 1,
            signal = Signal.HOLD,
            confidence = 0.0,
            suggestedQuantity = 0,
            dataQuality = "OK",
            reason = "прогрев",
            processingTimeMs = 1,
            metadata = mapOf("targetPosition" to "0"),
            eventId = eventId
        )
    }

    private fun candle(): Candle {
        return Candle(
            instrument = Instrument("SBER"),
            sequenceNumber = 1,
            open = 1.0,
            high = 1.0,
            low = 1.0,
            close = 1.0,
            volume = 1.0,
            runId = "run"
        )
    }

    private class RecordingSender : OutboundSender {
        val sent = mutableListOf<String>()
        override fun send(topic: String, key: String, value: String) {
            sent += value
        }
    }

    private data class HandlerFixture(
        val config: EnvConfig,
        val session: RegistrationSession,
        val handler: IncomingEventHandler
    )
}
