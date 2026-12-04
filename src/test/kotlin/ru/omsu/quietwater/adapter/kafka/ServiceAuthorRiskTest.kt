package ru.omsu.quietwater.adapter.kafka

import com.typesafe.config.ConfigFactory
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import org.apache.kafka.common.KafkaException
import org.slf4j.LoggerFactory
import ru.omsu.quietwater.adapter.config.EnvConfig
import ru.omsu.quietwater.adapter.kafka.inbound.IncomingEventHandler
import ru.omsu.quietwater.adapter.kafka.inbound.UnreadableEvent
import ru.omsu.quietwater.adapter.kafka.inbound.recordDelivery
import ru.omsu.quietwater.adapter.kafka.inbound.RecordDelivery
import ru.omsu.quietwater.adapter.kafka.outbound.KafkaRecommendationPublisher
import ru.omsu.quietwater.adapter.logging.StructuredLog
import ru.omsu.quietwater.adapter.persistence.InMemoryInstrumentWindowStore
import ru.omsu.quietwater.adapter.persistence.InMemoryRunState
import ru.omsu.quietwater.application.candle.ClosedCandleCommand
import ru.omsu.quietwater.application.candle.ProcessClosedCandle
import ru.omsu.quietwater.application.health.GetHealthStatus
import ru.omsu.quietwater.application.port.outbound.ComponentStatus
import ru.omsu.quietwater.application.port.outbound.HealthProbe
import ru.omsu.quietwater.application.port.outbound.OutboundSender
import ru.omsu.quietwater.application.port.outbound.OverallStatus
import ru.omsu.quietwater.application.port.outbound.ProbeResult
import ru.omsu.quietwater.application.registration.RegistrationCredentials
import ru.omsu.quietwater.application.registration.RegistrationPhase
import ru.omsu.quietwater.application.registration.RegistrationSession
import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.candle.Instrument
import ru.omsu.quietwater.domain.expert.ExpertReading
import ru.omsu.quietwater.domain.expert.StackParameters
import ru.omsu.quietwater.domain.expert.TradingExpert
import ru.omsu.quietwater.domain.signal.Signal
import ru.omsu.quietwater.domain.strategy.StackedIntradayStrategy
import ru.omsu.quietwater.domain.walkforward.WalkForwardParameters
import java.time.Instant
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Риски автора сервиса из docs/docs_teacher_platform/risks.md:
 * окно и одна рекомендация, идентичность повтора, разрез runId+тикер,
 * лоты, учебная группа вместо market, деградация порядка, закрытие без переворота.
 * Обратные проверки: битое сообщение не публикует рекомендацию и не блокирует следующую свечу.
 */
class ServiceAuthorRiskTest {

    @Test
    fun candleKeepsSliceIdentityAndStudyGroup() {
        val fixture = fixture()
        fixture.handler.handle(registered())
        fixture.handler.handle(candle(eventId = "candle-51", sequence = 51, close = "281.40"))

        val payload = fixture.recommendations().single()
        assertEquals("candle-51", payload.text("sourceEventId"))
        assertEquals("run-1", payload.text("runId"))
        assertEquals(51L, payload.long("sequenceNumber"))
        assertEquals("SBER", payload.text("instrument"))
        assertTrue(payload["instrument"] is JsonPrimitive)
        assertEquals("test-group", payload.text("groupId"))
        assertEquals("HOLD", payload.text("signal"))
        assertEquals(0.0, payload.number("confidence"))
        assertEquals(0L, payload.long("suggestedQuantity"))
        assertEquals("OK", payload.text("dataQuality"))
        assertEquals("student", payload.text("secretKey"))
        assertTrue((payload.long("processingTimeMs") ?: -1L) >= 0L)
        assertEquals("run-1-chain", fixture.envelopes().single().correlationId)
        assertEquals("candle-51", fixture.envelopes().single().causationId)
        assertFalse(fixture.sender.sent.single().value.contains("test-secret"))
        assertFalse(fixture.sender.sent.single().value.contains("\"groupId\":\"market\""))
        assertEquals(listOf(51L), fixture.sequences("run-1", "SBER"))
    }

    @Test
    fun sequenceGapDoesNotInventACandle() {
        val fixture = fixture()
        fixture.handler.handle(registered())
        fixture.handler.handle(candle(eventId = "candle-51", sequence = 51))
        fixture.handler.handle(candle(eventId = "candle-53", sequence = 53))

        assertEquals(listOf(51L, 53L), fixture.recommendations().map { it.long("sequenceNumber") })
        assertEquals(listOf(51L, 53L), fixture.sequences("run-1", "SBER"))
        assertEquals(53L, fixture.state.lastSequence("run-1", "SBER"))
        assertEquals(2, fixture.store.window("run-1", Instrument("SBER")).size)
    }

    @Test
    fun oneSliceOnTwoTickersIsTwoDecisions() {
        val fixture = fixture()
        fixture.handler.handle(registered())
        fixture.handler.handle(candle(eventId = "sber-51", sequence = 51, ticker = "SBER"))
        fixture.handler.handle(candle(eventId = "gazp-51", sequence = 51, ticker = "GAZP"))

        val sent = fixture.recommendations()
        assertEquals(listOf("SBER", "GAZP"), sent.map { it.text("instrument") })
        assertEquals(listOf(51L, 51L), sent.map { it.long("sequenceNumber") })
        assertEquals(listOf("SBER", "GAZP"), fixture.sender.sent.map { it.key })
        assertEquals(1, fixture.store.window("run-1", Instrument("SBER")).size)
        assertEquals(1, fixture.store.window("run-1", Instrument("GAZP")).size)
    }

    @Test
    fun twoRunsDoNotShareAWindow() {
        val fixture = fixture()
        fixture.handler.handle(registered())
        fixture.handler.handle(candle(eventId = "run-a-1", runId = "run-a", sequence = 1))
        fixture.handler.handle(candle(eventId = "run-b-1", runId = "run-b", sequence = 1))

        assertEquals(listOf("run-a", "run-b"), fixture.recommendations().map { it.text("runId") })
        assertEquals(1, fixture.store.window("run-a", Instrument("SBER")).size)
        assertEquals(1, fixture.store.window("run-b", Instrument("SBER")).size)
        assertEquals(1L, fixture.state.lastSequence("run-a", "SBER"))
        assertEquals(1L, fixture.state.lastSequence("run-b", "SBER"))
    }

    @Test
    fun replayAfterDedupEvictionKeepsTheSameRecommendation() {
        val fixture = fixture(dedupCapacity = 1)
        fixture.handler.handle(registered())
        fixture.handler.handle(candle(eventId = "candle-a", sequence = 1))
        fixture.handler.handle(candle(eventId = "candle-b", sequence = 2))
        fixture.handler.handle(candle(eventId = "candle-a", sequence = 1))

        val bodies = fixture.recommendations()
        assertEquals(3, bodies.size)
        assertEquals(bodies[0].text("recommendationId"), bodies[2].text("recommendationId"))
        assertEquals("candle-a", bodies[0].text("sourceEventId"))
        assertEquals("candle-a", bodies[2].text("sourceEventId"))
        assertEquals(listOf(1L, 2L), fixture.sequences("run-1", "SBER"))
    }

    @Test
    fun duplicateDeliveryWhileRememberedPublishesOnce() {
        val fixture = fixture()
        fixture.handler.handle(registered())
        fixture.handler.handle(candle(eventId = "candle-a", sequence = 1))
        fixture.handler.handle(candle(eventId = "candle-a", sequence = 1))

        assertEquals(1, fixture.sender.sent.size)
        assertEquals(listOf(1L), fixture.sequences("run-1", "SBER"))
    }

    @Test
    fun outOfOrderCandleIsDegradedAndTheNextOneStillAnswers() {
        val fixture = fixture()
        fixture.handler.handle(registered())
        fixture.handler.handle(candle(eventId = "candle-5", sequence = 5))
        fixture.handler.handle(candle(eventId = "candle-4", sequence = 4))
        fixture.handler.handle(candle(eventId = "candle-6", sequence = 6))

        val decisions = fixture.recommendations()
        assertEquals(3, decisions.size)
        assertEquals("DEGRADED", decisions[1].text("dataQuality"))
        assertEquals("HOLD", decisions[1].text("signal"))
        assertEquals(0L, decisions[1].long("suggestedQuantity"))
        assertEquals(4L, decisions[1].long("sequenceNumber"))
        assertEquals("OK", decisions[2].text("dataQuality"))
        assertEquals(6L, decisions[2].long("sequenceNumber"))
        assertEquals(6L, fixture.state.lastSequence("run-1", "SBER"))
    }

    @Test
    fun candleWithoutSessionFieldsStillGetsOneHold() {
        val fixture = fixture()
        fixture.handler.handle(registered())
        fixture.handler.handle(
            candle(
                eventId = "old-1",
                sequence = 7,
                tradingDate = null,
                sessionPhase = null
            )
        )

        val payload = fixture.recommendations().single()
        assertEquals("HOLD", payload.text("signal"))
        assertEquals(0.0, payload.number("confidence"))
        assertEquals(0L, payload.long("suggestedQuantity"))
        assertEquals(7L, payload.long("sequenceNumber"))
        assertEquals("OK", payload.text("dataQuality"))
    }

    @Test
    fun executionResultDoesNotChangeTheNextDecision() {
        val fixture = fixture()
        fixture.handler.handle(registered())
        fixture.handler.handle(candle(eventId = "candle-1", sequence = 1))
        fixture.handler.handle(executionResult())
        fixture.handler.handle(candle(eventId = "candle-2", sequence = 2))

        val decisions = fixture.recommendations()
        assertEquals(2, decisions.size)
        assertEquals(0L, decisions[0].long("suggestedQuantity"))
        assertEquals(0L, decisions[1].long("suggestedQuantity"))
        assertEquals("HOLD", decisions[1].text("signal"))
        assertTrue(fixture.state.positions().isEmpty())
    }

    @Test
    fun flattenClosePublishesOneLotWithoutReversal() {
        val session = RegistrationSession()
        session.accept(RegistrationCredentials("llnightll", "test-group", "student"))
        val sender = RecordingSender()
        val strategy = openingStrategy()
        val processor = ProcessClosedCandle(
            store = InMemoryInstrumentWindowStore(maxCandlesPerInstrument = 64),
            strategy = strategy,
            publisher = KafkaRecommendationPublisher(
                config = config(),
                session = session,
                sender = sender,
                codec = PlatformEventCodec(),
                log = StructuredLog(LoggerFactory.getLogger("test.risk.flatten")),
                clock = { Instant.parse("2026-04-01T10:00:00Z") }
            ),
            runState = InMemoryRunState()
        )
        OPEN_PATH.indices.take(OPEN_INDEX + 1).forEach { index ->
            processor.handle(openCommand(index, "MAIN_SESSION"))
        }
        processor.handle(openCommand(OPEN_INDEX + 1, "FLATTEN"))

        val closed = sender.sent.last().payload()
        assertEquals("SELL", closed.text("signal"))
        assertEquals(1L, closed.long("suggestedQuantity"))
        assertEquals("CLOSE", closed.metadata().text("positionEffect"))
        assertEquals(0L, closed.metadata().long("targetPosition"))
        assertEquals("0", closed.metadata().text("positionLots"))
        assertTrue(strategy.exportPositions().isEmpty())
    }

    @Test
    fun brokerUpDoesNotMeanATradeWasSent() {
        val health = GetHealthStatus(
            serviceName = "quiet-water",
            serviceVersion = "1.0.0",
            probes = listOf(
                object : HealthProbe {
                    override val componentName: String = "messageBroker"
                    override fun inspect(): ProbeResult = ProbeResult(ComponentStatus.UP, "соединение есть")
                }
            )
        )

        val snapshot = health.execute()

        assertEquals(OverallStatus.UP, snapshot.status)
        assertEquals("quiet-water", snapshot.service)
        assertFalse(snapshot.components.values.any { it.details.contains("test-secret") })
        assertFalse(snapshot.components.values.any { it.details.contains("student") })
    }

    @Test
    fun kafkaGroupStaysSeparateFromTheStudyGroup() {
        val config = config()
        val properties = KafkaClientProperties(config).consumer()

        assertEquals("quiet-water-risk", properties.getProperty(KafkaClientProperties.GROUP_ID))
        assertEquals("test-group", config.studyGroup)
        assertEquals("SCRAM-SHA-256", properties.getProperty(KafkaClientProperties.SASL_MECHANISM))
        assertEquals("false", properties.getProperty(KafkaClientProperties.ENABLE_AUTO_COMMIT))
    }

    @Test
    fun brokenMessagesPublishNothingAndTheNextCandleStillDoes() {
        val fixture = fixture()
        fixture.handler.handle(registered())

        assertFailsWith<UnreadableEvent> { fixture.handler.handle("{") }
        assertFailsWith<UnreadableEvent> { fixture.handler.handle(candle(eventId = " ", sequence = 1)) }
        assertFailsWith<UnreadableEvent> { fixture.handler.handle(candle(eventId = "bad-schema", sequence = 1, schemaVersion = "9.9")) }
        assertFailsWith<UnreadableEvent> { fixture.handler.handle(candle(eventId = "bad-close", sequence = 1, close = "нет")) }
        assertFailsWith<UnreadableEvent> { fixture.handler.handle(candle(eventId = "bad-seq", sequenceText = "51.5")) }
        assertFailsWith<UnreadableEvent> {
            fixture.handler.handle(candle(eventId = "bad-instrument", sequence = 1, instrumentJson = "15"))
        }
        assertFailsWith<IllegalArgumentException> {
            fixture.handler.handle(candle(eventId = "inverted", sequence = 1, high = "100.00", low = "200.00"))
        }
        assertFailsWith<IllegalArgumentException> {
            fixture.handler.handle(candle(eventId = "negative", sequence = -1))
        }
        listOf("ACCEPTED", "LATE", "REJECTED", "DUPLICATE", "INVALID").forEach { status ->
            fixture.handler.handle(executionResult(status))
        }
        fixture.handler.handle(foreignRegistration())

        assertTrue(fixture.sender.sent.isEmpty())
        assertEquals(RegistrationPhase.ACCEPTED, fixture.session.phase())

        fixture.handler.handle(candle(eventId = "after-garbage", sequence = 8))

        val payload = fixture.recommendations().single()
        assertEquals("after-garbage", payload.text("sourceEventId"))
        assertEquals(8L, payload.long("sequenceNumber"))
        assertEquals("HOLD", payload.text("signal"))
    }

    @Test
    fun unreadableAndIllegalCandlesAreSkippedWithoutStoppingTheLoop() {
        assertEquals(RecordDelivery.SKIP, recordDelivery(UnreadableEvent("json"), stillRunning = true))
        assertEquals(RecordDelivery.SKIP, recordDelivery(IllegalArgumentException("high < low"), stillRunning = true))
        assertEquals(RecordDelivery.RETRY, recordDelivery(KafkaException("broker"), stillRunning = true))
    }

    @Test
    fun rejectedRegistrationDoesNotPublishAndDoesNotTrapTheNextCandle() {
        val fixture = fixture()
        fixture.handler.handle(candle(eventId = "before-reject", sequence = 1))
        fixture.handler.handle(rejected())
        fixture.handler.handle(candle(eventId = "after-reject", sequence = 2))

        assertTrue(fixture.sender.sent.isEmpty())
        assertEquals(RegistrationPhase.REJECTED, fixture.session.phase())
        assertEquals(listOf(2L), fixture.sequences("run-1", "SBER"))
    }

    @Test
    fun registrationWithoutStatusDoesNotOpenTheSession() {
        val fixture = fixture()
        fixture.handler.handle(candle(eventId = "buffered", sequence = 1))

        val error = assertFailsWith<UnreadableEvent> {
            fixture.handler.handle(registered(status = "LATE"))
        }

        assertTrue(error.message.orEmpty().contains("status"))
        assertEquals(RegistrationPhase.PENDING, fixture.session.phase())
        assertTrue(fixture.sender.sent.isEmpty())

        fixture.handler.handle(registered())
        assertEquals(1, fixture.sender.sent.size)
        assertEquals("buffered", fixture.recommendations().single().text("sourceEventId"))
    }

    private fun fixture(dedupCapacity: Int = 100): Fixture {
        val config = config()
        val log = StructuredLog(LoggerFactory.getLogger("test.service.risk"))
        val codec = PlatformEventCodec()
        val session = RegistrationSession()
        val sender = RecordingSender()
        val store = InMemoryInstrumentWindowStore(maxCandlesPerInstrument = 64)
        val state = InMemoryRunState()
        val handler = IncomingEventHandler(
            config = config,
            session = session,
            processClosedCandle = ProcessClosedCandle(
                store = store,
                strategy = config.intradayStrategy(),
                publisher = KafkaRecommendationPublisher(
                    config = config,
                    session = session,
                    sender = sender,
                    codec = codec,
                    log = log,
                    clock = { Instant.parse("2026-04-01T10:00:00Z") }
                ),
                runState = state
            ),
            mapper = CandleMessageMapper(),
            codec = codec,
            processed = ProcessedEventIds(capacity = dedupCapacity),
            log = log
        )
        return Fixture(session, sender, handler, store, state, codec)
    }

    private fun config(): EnvConfig {
        return EnvConfig(
            config = ConfigFactory.load().resolve(),
            environment = mapOf(
                "KAFKA_BOOTSTRAP_SERVERS" to "localhost:9094",
                "KAFKA_USERNAME" to "student",
                "KAFKA_PASSWORD" to "test-secret",
                "KAFKA_TOPIC" to "market.candle.internal",
                "KAFKA_GROUP_ID" to "quiet-water-risk",
                "GROUP_ID" to "test-group"
            )
        )
    }

    private fun registered(status: String = "REGISTERED"): String {
        return """
            {
              "eventId": "accepted-1",
              "eventType": "account.registration.result",
              "schemaVersion": "1.0",
              "occurredAt": "2026-04-01T09:00:00Z",
              "correlationId": "registration-1",
              "causationId": "registration-1",
              "producer": "platform",
              "payload": {
                "secretKey": "student",
                "accountId": "llnightll",
                "accountName": "Quiet Water",
                "groupId": "test-group",
                "strategyId": "quiet-water",
                "serviceName": "quiet-water",
                "status": "$status",
                "reason": "Account service has been registered."
              }
            }
        """.trimIndent()
    }

    private fun rejected(): String {
        return registered(status = "REJECTED").replace("accepted-1", "rejected-1")
    }

    private fun foreignRegistration(): String {
        return """
            {
              "eventId": "foreign-1",
              "eventType": "account.registration.result",
              "schemaVersion": "1.0",
              "occurredAt": "2026-04-01T09:00:01Z",
              "correlationId": "other-request",
              "causationId": "other-request",
              "producer": "platform",
              "payload": {
                "secretKey": "other-key",
                "accountId": "other-account",
                "accountName": "Другой студент",
                "groupId": "other-group",
                "status": "REGISTERED"
              }
            }
        """.trimIndent()
    }

    private fun executionResult(status: String = "EXECUTED"): String {
        return """
            {
              "eventId": "result-$status",
              "eventType": "strategy.recommendation.result",
              "schemaVersion": "1.0",
              "occurredAt": "2026-04-01T10:00:02Z",
              "correlationId": "run-1-chain",
              "causationId": "recommendation-unknown",
              "producer": "platform",
              "payload": {
                "recommendationId": "recommendation-unknown",
                "accountId": "llnightll",
                "strategyId": "quiet-water",
                "instrument": "SBER",
                "sequenceNumber": 1,
                "recommendationStatus": "$status",
                "accountExecution": {
                  "status": "$status",
                  "quantity": 10,
                  "price": "281.40"
                }
              }
            }
        """.trimIndent()
    }

    private fun candle(
        eventId: String,
        runId: String = "run-1",
        ticker: String = "SBER",
        sequence: Long = 1,
        sequenceText: String? = null,
        close: String = "281.40",
        high: String = close,
        low: String = close,
        tradingDate: String? = "2026-04-01",
        sessionPhase: String? = "MAIN_SESSION",
        schemaVersion: String = "1.0",
        instrumentJson: String? = null
    ): String {
        val sequenceJson = sequenceText ?: sequence.toString()
        val instrument = instrumentJson ?: """
            {"ticker": "$ticker", "figi": "", "currency": "RUB", "lotSize": 10}
        """.trimIndent()
        val tradingDateJson = tradingDate?.let { "\"tradingDate\": \"$it\"," }.orEmpty()
        val sessionJson = sessionPhase?.let { "\"sessionPhase\": \"$it\"," }.orEmpty()
        return """
            {
              "eventId": "$eventId",
              "eventType": "market.candle.closed",
              "schemaVersion": "$schemaVersion",
              "occurredAt": "2026-04-01T10:00:00Z",
              "correlationId": "$runId-chain",
              "causationId": null,
              "producer": "market-data-loader",
              "payload": {
                "runId": "$runId",
                "groupId": "market",
                "instrument": $instrument,
                "timeframe": "1m",
                "sequenceNumber": $sequenceJson,
                "candleTime": "2026-04-01T08:00:00Z",
                $tradingDateJson
                $sessionJson
                "open": "$close",
                "high": "$high",
                "low": "$low",
                "close": "$close",
                "volume": 150000,
                "isWarmup": false
              }
            }
        """.trimIndent()
    }

    private fun openingStrategy(): StackedIntradayStrategy {
        val signals = List(OPEN_PATH.size) { index ->
            if (index == 1 || index == 4 || index == OPEN_INDEX) Signal.BUY else Signal.HOLD
        }
        return StackedIntradayStrategy(
            parameters = WalkForwardParameters(
                learnSize = 5,
                examSize = 3,
                horizon = 2,
                scoreWindow = 4,
                passThreshold = 0.5,
                rsiPeriod = 3,
                rsiOversold = 30,
                rsiOverbought = 70
            ),
            stackParameters = StackParameters(
                emaPeriod = 100,
                emaFastPeriod = 50,
                bollingerPeriod = 50,
                bollingerMultiplier = 2.0,
                macdFast = 12,
                macdSlow = 40,
                macdSignal = 9,
                higherFactor = 5,
                higherEmaPeriod = 20,
                volumeLookback = 20,
                rangeLookback = 20,
                minResolved = 1,
                dojiBodyRatio = 0.1,
                vwapBand = 2.0,
                vwapMinimum = 100,
                squeezeLookback = 50,
                squeezeRatio = 0.5,
                emaTrendPeriod = 200,
                grabLookback = 45
            ),
            experts = listOf("rsi", "vwap", "trend", "three-soldiers").map { name ->
                ScriptedExpert(name, signals)
            }
        )
    }

    private fun openCommand(index: Int, phase: String): ClosedCandleCommand {
        val close = OPEN_PATH[index]
        return ClosedCandleCommand(
            sourceEventId = "open-$index",
            correlationId = "run-1",
            candle = Candle(
                instrument = Instrument("SBER"),
                sequenceNumber = index.toLong() + 1,
                open = close,
                high = close,
                low = close,
                close = close,
                volume = 1.0,
                runId = "run-1",
                tradingDate = "2026-04-01",
                sessionPhase = phase
            )
        )
    }

    private class ScriptedExpert(
        override val name: String,
        private val signals: List<Signal>
    ) : TradingExpert {
        override val minimumCandles: Int = 1

        override fun read(series: List<Candle>): ExpertReading {
            return ExpertReading(name = name, signal = signals[series.lastIndex], ready = true)
        }
    }

    private class RecordingSender : OutboundSender {
        val sent = mutableListOf<Sent>()

        override fun send(topic: String, key: String, value: String) {
            sent += Sent(topic, key, value)
        }
    }

    private data class Sent(val topic: String, val key: String, val value: String)

    private class Fixture(
        val session: RegistrationSession,
        val sender: RecordingSender,
        val handler: IncomingEventHandler,
        val store: InMemoryInstrumentWindowStore,
        val state: InMemoryRunState,
        val codec: PlatformEventCodec
    ) {
        fun envelopes() = sender.sent.map { codec.decode(it.value) }

        fun recommendations(): List<JsonObject> = envelopes().map { it.payload.jsonObject }

        fun sequences(runId: String, ticker: String): List<Long> {
            return store.window(runId, Instrument(ticker)).map { it.sequenceNumber }
        }
    }

    private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.number(name: String): Double? = (this[name] as? JsonPrimitive)?.doubleOrNull

    private fun JsonObject.long(name: String): Long? = (this[name] as? JsonPrimitive)?.longOrNull

    private fun JsonObject.metadata(): JsonObject = this["metadata"] as JsonObject

    private fun Sent.payload(): JsonObject = PlatformEventCodec().decode(value).payload.jsonObject

    companion object {
        val OPEN_PATH: List<Double> = listOf(10.0, 10.0, 10.0, 11.0, 11.0, 11.0, 12.0, 12.0, 12.0, 13.0, 13.0, 13.0)
        const val OPEN_INDEX: Int = 9
    }
}
