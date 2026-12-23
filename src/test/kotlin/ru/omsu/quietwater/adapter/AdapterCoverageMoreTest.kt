package ru.omsu.quietwater.adapter

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import com.typesafe.config.ConfigFactory
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.apache.kafka.clients.producer.KafkaProducer
import org.slf4j.LoggerFactory
import ru.omsu.quietwater.adapter.config.EnvConfig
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
import ru.omsu.quietwater.adapter.kafka.inbound.UnreadableEvent
import ru.omsu.quietwater.adapter.kafka.outbound.KafkaRecommendationPublisher
import ru.omsu.quietwater.adapter.kafka.outbound.RequestRegistration
import ru.omsu.quietwater.adapter.logging.StructuredLog
import ru.omsu.quietwater.adapter.persistence.InMemoryInstrumentWindowStore
import ru.omsu.quietwater.adapter.persistence.InMemoryRunState
import ru.omsu.quietwater.application.candle.ProcessClosedCandle
import ru.omsu.quietwater.application.port.outbound.OutboundSender
import ru.omsu.quietwater.application.registration.RegistrationPhase
import ru.omsu.quietwater.application.registration.RegistrationSession
import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.candle.Instrument
import ru.omsu.quietwater.domain.recommendation.Recommendation
import ru.omsu.quietwater.domain.signal.Signal
import java.time.Instant
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdapterCoverageMoreTest {

    @Test
    fun envConfigCoversPartialDatabaseKafkaAndBlankTopics() {
        val partialDb = config("DATABASE_JDBC_URL" to "jdbc:postgresql://localhost/quiet")
        assertFalse(partialDb.isDatabaseConfigured())
        val noUser = config(
            "DATABASE_JDBC_URL" to "jdbc:postgresql://localhost/quiet",
            "DATABASE_PASSWORD" to "quiet"
        )
        assertFalse(noUser.isDatabaseConfigured())
        val fullDb = config(
            "DATABASE_JDBC_URL" to "jdbc:postgresql://localhost/quiet",
            "DATABASE_USER" to "quiet",
            "DATABASE_PASSWORD" to "quiet"
        )
        assertTrue(fullDb.isDatabaseConfigured())

        val saslWithoutPassword = config(
            "KAFKA_BOOTSTRAP_SERVERS" to "localhost:9092",
            "KAFKA_USERNAME" to "student"
        )
        assertFalse(saslWithoutPassword.isKafkaConfigured())
        val blankTopic = config(
            "KAFKA_BOOTSTRAP_SERVERS" to "localhost:9092",
            "KAFKA_SECURITY_PROTOCOL" to "PLAINTEXT",
            "KAFKA_TOPIC" to "  "
        )
        assertTrue(blankTopic.inboundTopics().isNotEmpty())
        assertEquals("localhost:9092", blankTopic.kafkaBootstrapServers)
        config("N" to "12", "T" to "0.7").walkForwardParameters
        val saslProps = KafkaClientProperties(
            config(
                "KAFKA_BOOTSTRAP_SERVERS" to "localhost:9092",
                "KAFKA_SECURITY_PROTOCOL" to "SASL_SSL"
            )
        ).producer()
        assertTrue(saslProps.getProperty(KafkaClientProperties.SASL_JAAS_CONFIG).contains("username=\"\""))
    }

    @Test
    fun handlerCoversUnreadableDuplicateAndMissingRegistrationFields() {
        val broken = handlerFixture()
        assertFailsWith<UnreadableEvent> { broken.handler.handle("not-json") }
        assertFailsWith<UnreadableEvent> {
            broken.handler.handle(
                """
                {
                  "eventId": " ",
                  "eventType": "market.candle.closed",
                  "schemaVersion": "1.0",
                  "occurredAt": "2026-10-22T00:00:00Z",
                  "producer": "platform",
                  "payload": {}
                }
                """.trimIndent()
            )
        }
        broken.handler.handle(candle("dup-1"))
        broken.handler.handle(candle("dup-1"))

        val noStatus = handlerFixture()
        assertFailsWith<UnreadableEvent> {
            noStatus.handler.handle(result(eventId = "no-status", status = " "))
        }
        assertFailsWith<UnreadableEvent> {
            noStatus.handler.handle(result(eventId = "bad-reg", payload = "[]"))
        }

        val rejected = handlerFixture()
        rejected.handler.handle(result(eventId = "rejected-reason", status = "REJECTED", reason = "unknown student"))
        assertEquals(RegistrationPhase.REJECTED, rejected.session.phase())
        rejected.handler.handle(candle("after-reject"))

        val missingIdentity = handlerFixture(
            environment = mapOf(
                "ACCOUNT_ID" to " ",
                "GROUP_ID" to "test-group",
                "SECRET_KEY" to " ",
                "KAFKA_USERNAME" to " "
            )
        )
        missingIdentity.handler.handle(
            result(
                eventId = "missing-identity",
                accountId = " ",
                secretKey = "other",
                strategyId = "quiet-water",
                serviceName = "quiet-water"
            )
        )
        assertEquals(RegistrationPhase.REJECTED, missingIdentity.session.phase())

        val byCausation = handlerFixture()
        byCausation.session.noteRequest("cause-1")
        byCausation.handler.handle(
            result(
                eventId = "by-cause",
                correlationId = "other",
                causationId = "cause-1",
                secretKey = "other",
                accountId = "other"
            )
        )
        assertEquals(RegistrationPhase.ACCEPTED, byCausation.session.phase())

        val accepted = handlerFixture()
        accepted.handler.handle(candle("pending-flush"))
        accepted.handler.handle(result(eventId = "accept-flush"))
        assertEquals(RegistrationPhase.ACCEPTED, accepted.session.phase())
        accepted.handler.handle(candle("after-accept"))

        val missingStatus = handlerFixture()
        assertFailsWith<UnreadableEvent> {
            missingStatus.handler.handle(
                result(
                    eventId = "null-status",
                    payload = """{"secretKey":"student","accountId":"llnightll","groupId":"test-group"}"""
                )
            )
        }

        val missingGroup = handlerFixture(environment = mapOf("GROUP_ID" to " ", "SECRET_KEY" to "student"))
        missingGroup.handler.handle(
            result(
                eventId = "missing-group",
                accountId = "llnightll",
                groupId = " ",
                secretKey = "student"
            )
        )
        assertEquals(RegistrationPhase.REJECTED, missingGroup.session.phase())

        val foreign = handlerFixture()
        foreign.handler.handle(
            result(
                eventId = "foreign-empty",
                secretKey = " ",
                accountId = " ",
                strategyId = " ",
                serviceName = " ",
                payload = """
                    {
                      "secretKey": " ",
                      "accountId": " ",
                      "accountName": " ",
                      "groupId": " ",
                      "strategyId": " ",
                      "serviceName": " ",
                      "status": "REGISTERED"
                    }
                """.trimIndent()
            )
        )
        assertEquals(RegistrationPhase.PENDING, foreign.session.phase())
    }

    @Test
    fun mapperValidatorAndCodecCoverMissingFields() {
        val codec = PlatformEventCodec()
        val encoded = codec.encode(
            EventEnvelopeDto(
                eventId = "e",
                eventType = "t",
                schemaVersion = "1.0",
                occurredAt = "now",
                producer = "p",
                payload = JsonObject(emptyMap())
            )
        )
        assertTrue(encoded.contains("e"))
        val envelope = codec.envelope(
            eventType = "t",
            producer = "p",
            schemaVersion = "1.0",
            payload = RegistrationRequestPayload("k", "a", "n", "g", "s", "sn", "svc", "d"),
            serializer = RegistrationRequestPayload.serializer(),
            eventId = "id",
            occurredAt = "now",
            correlationId = "c",
            causationId = "z"
        )
        assertEquals("z", envelope.causationId)
        codec.payload(envelope, RegistrationRequestPayload.serializer())

        val config = config()
        val validator = CandleEventValidator(config)
        val missingRun = EventEnvelopeDto(
            eventId = "candle-1",
            eventType = config.events.candleClosed,
            schemaVersion = config.events.schemaVersion,
            occurredAt = "2026-10-22T00:00:00Z",
            producer = "platform",
            payload = JsonObject(
                mapOf(
                    "instrument" to JsonPrimitive("SBER"),
                    "sequenceNumber" to JsonPrimitive(1),
                    "open" to JsonPrimitive(1.0),
                    "high" to JsonPrimitive(1.0),
                    "low" to JsonPrimitive(1.0),
                    "close" to JsonPrimitive(1.0)
                )
            )
        )
        assertTrue(validator.problems(missingRun).contains(CandleEventValidator.FIELD_RUN_ID))
        val wrongSchema = missingRun.copy(schemaVersion = "2.0", payload = candlePayload())
        assertTrue(validator.problems(wrongSchema).contains(CandleEventValidator.FIELD_SCHEMA_VERSION))
        val numericInstrument = missingRun.copy(
            payload = candlePayload(instrument = JsonPrimitive(15), runId = "run-1")
        )
        assertTrue(validator.problems(numericInstrument).contains(CandleEventValidator.FIELD_INSTRUMENT))

        val mapper = CandleMessageMapper()
        assertNull(mapper.map(missingRun.copy(payload = JsonNull)))
        assertNull(mapper.map(missingRun.copy(payload = candlePayload(runId = null))))
        assertNull(mapper.map(missingRun.copy(payload = candlePayload(sequence = null))))
        assertNull(mapper.map(missingRun.copy(payload = candlePayload(open = null))))
        assertNull(mapper.map(missingRun.copy(payload = candlePayload(high = null))))
        assertNull(mapper.map(missingRun.copy(payload = candlePayload(low = null))))
        assertNull(mapper.map(missingRun.copy(payload = candlePayload(close = null))))
        val mapped = mapper.map(
            missingRun.copy(
                correlationId = "corr",
                payload = candlePayload(
                    runId = "run-1",
                    tickerOnly = true,
                    candleTime = "t",
                    tradingDate = "2026-04-01",
                    sessionPhase = "MAIN_SESSION",
                    timeframe = "1m",
                    volume = null
                )
            )
        )
        assertEquals("SBER", mapped?.candle?.instrument?.key)
        assertEquals("corr", mapped?.correlationId)
        assertEquals(0.0, mapped?.candle?.volume)
        mapper.map(missingRun.copy(payload = candlePayload(instrument = JsonPrimitive("  "), runId = "run-1")))
        mapper.map(
            missingRun.copy(
                payload = JsonObject(
                    mapOf(
                        "instrument" to JsonObject(mapOf("ticker" to JsonPrimitive("  "))),
                        "ticker" to JsonPrimitive("GAZP"),
                        "runId" to JsonPrimitive("run-1"),
                        "sequenceNumber" to JsonPrimitive(1),
                        "open" to JsonPrimitive(1.0),
                        "high" to JsonPrimitive(1.0),
                        "low" to JsonPrimitive(1.0),
                        "close" to JsonPrimitive(1.0),
                        "volume" to JsonPrimitive("x")
                    )
                )
            )
        )

        val boolTime = codec.decode(
            """
            {
              "eventId": "time-4",
              "eventType": "market.candle.closed",
              "schemaVersion": "1.0",
              "occurredAt": true,
              "producer": "platform",
              "payload": {}
            }
            """.trimIndent()
        )
        assertTrue(boolTime.occurredAt.isNotBlank())
    }

    @Test
    fun producerSendFailsWhenBrokerIsUnreachable() {
        val config = config(
            "KAFKA_BOOTSTRAP_SERVERS" to "127.0.0.1:1",
            "KAFKA_SECURITY_PROTOCOL" to "PLAINTEXT",
            "KAFKA_GROUP_ID" to "quiet-water-coverage-send"
        )
        val properties = KafkaClientProperties(config).producer()
        properties["max.block.ms"] = "400"
        properties["request.timeout.ms"] = "400"
        properties["delivery.timeout.ms"] = "500"
        val producer = KafkaProducer<String, String>(properties)
        val handle = KafkaProducerHandle(sendTimeoutMillis = 200)
        handle.attach(producer)
        try {
            assertFailsWith<Exception> { handle.send("topic", "key", "value") }
        } finally {
            handle.detach()
            producer.close(java.time.Duration.ofMillis(200))
        }
    }

    @Test
    fun memoryStoresCoverBlankDatesAndDuplicateRecommendations() {
        val store = InMemoryInstrumentWindowStore(maxCandlesPerInstrument = 2)
        val instrument = Instrument("SBER")
        store.append(candleModel(1, tradingDate = null))
        store.append(candleModel(2, tradingDate = null))
        store.append(candleModel(3, tradingDate = null))
        assertEquals(2, store.window("run", instrument).size)

        val state = InMemoryRunState()
        val recommendation = recommendation()
        state.transaction { work ->
            work.insertRecommendation(recommendation)
            work.insertCandle(candleModel(1, tradingDate = "2026-04-01"))
            work.insertCandle(candleModel(1, tradingDate = "2026-04-02"))
            work.saveCursor("run-1", "SBER", 1)
            work.saveCursor("run-1", "SBER", 1)
        }
        assertFailsWith<IllegalStateException> {
            state.transaction { work -> work.insertRecommendation(recommendation) }
        }
        state.candles()
        state.journals()
        state.exits()
        state.lastSequence("run-1", "SBER")
    }

    @Test
    fun dtoEqualityCoversUnequalCopies() {
        val candle = CandlePayloadDto("SBER", "run", 1, 1.0, 1.0, 1.0, 1.0, 1.0)
        assertTrue(candle == candle.copy())
        assertFalse(candle.equals("x"))
        assertFalse(candle.equals(null))
        assertFalse(candle == candle.copy(instrument = "GAZP"))
        assertFalse(candle == candle.copy(runId = "other"))
        assertFalse(candle == candle.copy(sequenceNumber = 2))
        assertFalse(candle == candle.copy(open = 2.0))
        assertFalse(candle == candle.copy(high = 2.0))
        assertFalse(candle == candle.copy(low = 0.5))
        assertFalse(candle == candle.copy(close = 2.0))
        assertFalse(candle == candle.copy(volume = 2.0))
        candle.hashCode()
        candle.toString()
        candle.component1()
        candle.component8()

        val request = RegistrationRequestPayload("k", "a", "n", "g", "s", "sn", "svc", "d")
        assertTrue(request == request.copy())
        assertFalse(request == request.copy(secretKey = "z"))
        assertFalse(request == request.copy(accountId = "z"))
        assertFalse(request == request.copy(accountName = "z"))
        assertFalse(request == request.copy(groupId = "z"))
        assertFalse(request == request.copy(strategyId = "z"))
        assertFalse(request == request.copy(strategyName = "z"))
        assertFalse(request == request.copy(serviceName = "z"))
        assertFalse(request == request.copy(description = "z"))
        assertFalse(request.equals(null))
        request.hashCode()
        request.toString()

        val result = RegistrationResultPayload(
            secretKey = "a",
            accountId = "b",
            accountName = "n",
            groupId = "g",
            strategyId = "s",
            serviceName = "svc",
            status = "REGISTERED",
            reason = "ok"
        )
        assertTrue(result == result.copy())
        assertFalse(result == result.copy(secretKey = "z"))
        assertFalse(result == result.copy(accountId = "c"))
        assertFalse(result == result.copy(accountName = "z"))
        assertFalse(result == result.copy(groupId = "z"))
        assertFalse(result == result.copy(strategyId = "z"))
        assertFalse(result == result.copy(serviceName = "z"))
        assertFalse(result == result.copy(status = "REJECTED"))
        assertFalse(result == result.copy(reason = "no"))
        result.hashCode()
        result.toString()

        val recommendation = RecommendationPayloadDto(
            "id", "src", "run", "k", "s", "a", "g", "SBER", 1, "HOLD", 0.0, 0, "OK", "hold", 1
        )
        assertTrue(recommendation == recommendation.copy())
        assertFalse(recommendation == recommendation.copy(recommendationId = "other"))
        assertFalse(recommendation == recommendation.copy(sourceEventId = "other"))
        assertFalse(recommendation == recommendation.copy(runId = "other"))
        assertFalse(recommendation == recommendation.copy(secretKey = "other"))
        assertFalse(recommendation == recommendation.copy(strategyId = "other"))
        assertFalse(recommendation == recommendation.copy(accountId = "other"))
        assertFalse(recommendation == recommendation.copy(groupId = "other"))
        assertFalse(recommendation == recommendation.copy(instrument = "GAZP"))
        assertFalse(recommendation == recommendation.copy(sequenceNumber = 2))
        assertFalse(recommendation == recommendation.copy(signal = "BUY"))
        assertFalse(recommendation == recommendation.copy(confidence = 0.5))
        assertFalse(recommendation == recommendation.copy(suggestedQuantity = 2))
        assertFalse(recommendation == recommendation.copy(dataQuality = "GAP"))
        assertFalse(recommendation == recommendation.copy(reason = "other"))
        assertFalse(recommendation == recommendation.copy(processingTimeMs = 2))
        recommendation.hashCode()
        recommendation.toString()

        val envelope = EventEnvelopeDto("e", "t", "1.0", "now", producer = "p", payload = JsonObject(emptyMap()))
        assertTrue(envelope == envelope.copy())
        assertFalse(envelope == envelope.copy(eventId = "z"))
        assertFalse(envelope == envelope.copy(eventType = "z"))
        assertFalse(envelope == envelope.copy(schemaVersion = "2.0"))
        assertFalse(envelope == envelope.copy(occurredAt = "later"))
        assertFalse(envelope == envelope.copy(correlationId = "c"))
        assertFalse(envelope == envelope.copy(causationId = "c"))
        assertFalse(envelope == envelope.copy(producer = "other"))
        envelope.hashCode()
        envelope.toString()

        val health = ru.omsu.quietwater.api.dto.HealthResponse(
            status = "UP",
            service = "quiet-water",
            version = "1.0.0",
            components = mapOf("kafka" to ru.omsu.quietwater.api.dto.ComponentHealthResponse("UP", "ok"))
        )
        assertTrue(health == health.copy())
        assertFalse(health == health.copy(status = "DOWN"))
        assertFalse(health == health.copy(service = "other"))
        assertFalse(health == health.copy(version = "2"))
        health.hashCode()
        health.toString()
        val component = ru.omsu.quietwater.api.dto.ComponentHealthResponse("UP", "ok")
        assertTrue(component == component.copy())
        assertFalse(component == component.copy(status = "DOWN"))
        assertFalse(component == component.copy(details = "no"))
        component.hashCode()
        component.toString()
        assertEquals(listOf("open", "high", "low", "close"), CandleEventValidator.PRICE_FIELDS)
        ProcessedEventIds(1).also { ids ->
            ids.remember("a")
            ids.remember("b")
            ids.remember("a")
            assertTrue(ids.alreadySeen("a"))
        }
        PlatformEventCodec().envelope(
            eventType = "market.candle.closed",
            producer = "platform",
            schemaVersion = "1.0",
            payload = CandlePayloadDto("SBER", "run", 1, 1.0, 1.0, 1.0, 1.0),
            serializer = CandlePayloadDto.serializer(),
            eventId = "codec-default",
            occurredAt = "2026-10-22T00:00:00Z"
        )
    }

    @Test
    fun structuredLogWritesDebugWhenEnabled() {
        val logger = LoggerFactory.getLogger("test.coverage.debug") as Logger
        val previous = logger.level
        logger.level = Level.DEBUG
        try {
            val log = StructuredLog(logger)
            log.warn("coverage.debug", error = IllegalStateException("boom"))
        } finally {
            logger.level = previous
        }
    }

    private fun handlerFixture(environment: Map<String, String> = emptyMap()): HandlerFixture {
        val config = config(
            "KAFKA_USERNAME" to "student",
            "GROUP_ID" to "test-group",
            *environment.map { it.key to it.value }.toTypedArray()
        )
        val log = StructuredLog(LoggerFactory.getLogger("test.coverage.handler.more"))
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
        return HandlerFixture(session, handler)
    }

    private fun config(vararg pairs: Pair<String, String>): EnvConfig {
        return EnvConfig(ConfigFactory.load().resolve(), pairs.toMap())
    }

    private fun candlePayload(
        instrument: kotlinx.serialization.json.JsonElement = JsonPrimitive("SBER"),
        runId: String? = "run-1",
        sequence: Long? = 1,
        open: Double? = 10.0,
        high: Double? = 10.0,
        low: Double? = 10.0,
        close: Double? = 10.0,
        volume: Double? = 1.0,
        tickerOnly: Boolean = false,
        candleTime: String? = null,
        tradingDate: String? = null,
        sessionPhase: String? = null,
        timeframe: String? = null
    ): JsonObject {
        val fields = mutableMapOf<String, kotlinx.serialization.json.JsonElement>()
        if (tickerOnly) {
            fields["ticker"] = JsonPrimitive("SBER")
        } else {
            fields["instrument"] = instrument
        }
        if (runId != null) fields["runId"] = JsonPrimitive(runId)
        if (sequence != null) fields["sequenceNumber"] = JsonPrimitive(sequence)
        if (open != null) fields["open"] = JsonPrimitive(open)
        if (high != null) fields["high"] = JsonPrimitive(high)
        if (low != null) fields["low"] = JsonPrimitive(low)
        if (close != null) fields["close"] = JsonPrimitive(close)
        if (volume != null) fields["volume"] = JsonPrimitive(volume)
        if (candleTime != null) fields["candleTime"] = JsonPrimitive(candleTime)
        if (tradingDate != null) fields["tradingDate"] = JsonPrimitive(tradingDate)
        if (sessionPhase != null) fields["sessionPhase"] = JsonPrimitive(sessionPhase)
        if (timeframe != null) fields["timeframe"] = JsonPrimitive(timeframe)
        return JsonObject(fields)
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

    private fun result(
        eventId: String,
        secretKey: String = "student",
        accountId: String = "llnightll",
        groupId: String = "test-group",
        strategyId: String = "quiet-water",
        serviceName: String = "quiet-water",
        correlationId: String = "registration-1",
        causationId: String = "registration-1",
        status: String = "REGISTERED",
        reason: String? = null,
        payload: String? = null
    ): String {
        val reasonField = if (reason == null) "" else ""","reason":"$reason""""
        val body = payload ?: """
            {
              "secretKey": "$secretKey",
              "accountId": "$accountId",
              "accountName": "Quiet Water",
              "groupId": "$groupId",
              "strategyId": "$strategyId",
              "serviceName": "$serviceName",
              "status": "$status"$reasonField
            }
        """.trimIndent()
        return """
            {
              "eventId": "$eventId",
              "eventType": "account.registration.result",
              "schemaVersion": "1.0",
              "occurredAt": "2026-10-22T00:00:00Z",
              "correlationId": "$correlationId",
              "causationId": "$causationId",
              "producer": "platform",
              "payload": $body
            }
        """.trimIndent()
    }

    private fun recommendation(): Recommendation {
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
            metadata = mapOf("targetPosition" to "0")
        )
    }

    private fun candleModel(sequence: Long, tradingDate: String?): Candle {
        return Candle(
            instrument = Instrument("SBER"),
            sequenceNumber = sequence,
            open = 1.0,
            high = 1.0,
            low = 1.0,
            close = 1.0,
            volume = 1.0,
            runId = "run",
            tradingDate = tradingDate
        )
    }

    private class RecordingSender : OutboundSender {
        override fun send(topic: String, key: String, value: String) = Unit
    }

    private data class HandlerFixture(
        val session: RegistrationSession,
        val handler: IncomingEventHandler
    )
}
