package ru.omsu.quietwater.application

import com.typesafe.config.ConfigFactory
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import ru.omsu.quietwater.QuietWaterApplication
import ru.omsu.quietwater.adapter.config.EnvConfig
import ru.omsu.quietwater.adapter.persistence.InMemoryInstrumentWindowStore
import ru.omsu.quietwater.adapter.persistence.InMemoryRunState
import ru.omsu.quietwater.application.candle.ClosedCandleCommand
import ru.omsu.quietwater.application.candle.ProcessClosedCandle
import ru.omsu.quietwater.application.port.outbound.RecommendationPublisher
import ru.omsu.quietwater.application.registration.RegistrationCredentials
import ru.omsu.quietwater.application.registration.RegistrationPhase
import ru.omsu.quietwater.application.registration.RegistrationSession
import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.candle.Instrument
import ru.omsu.quietwater.domain.expert.StackParameters
import ru.omsu.quietwater.domain.recommendation.Recommendation
import ru.omsu.quietwater.domain.strategy.StackedIntradayStrategy
import ru.omsu.quietwater.domain.walkforward.WalkForwardParameters
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ApplicationCoverageTest {

    @Test
    fun registrationSessionRejectsBlankOwnership() {
        val session = RegistrationSession()
        assertFalse(session.owns(null))
        assertFalse(session.owns(" "))
        session.noteRequest("req-1")
        assertTrue(session.owns("req-1"))
        session.accept(RegistrationCredentials("a", "g", "k"))
        assertEquals(RegistrationPhase.ACCEPTED, session.phase())
        assertTrue(session.canPublish())
        session.reject("no")
        assertEquals("no", session.rejectionReason())
        assertFalse(session.canPublish())
    }

    @Test
    fun processClosedCandleRestoresPendingAndBlankCorrelation() {
        val state = InMemoryRunState()
        val published = mutableListOf<Recommendation>()
        val store = InMemoryInstrumentWindowStore(16)
        val strategy = strategy()
        val processor = ProcessClosedCandle(
            store = store,
            strategy = strategy,
            publisher = object : RecommendationPublisher {
                override fun publish(recommendation: Recommendation): Boolean {
                    published += recommendation
                    return published.size > 1
                }
            },
            runState = state
        )
        processor.publishPending()
        val first = processor.handle(command(correlationId = " "))
        assertEquals("run-1", first.correlationId)
        assertEquals(1, state.unpublished().size)
        processor.publishPending()
        assertTrue(state.unpublished().isEmpty())

        val again = processor.handle(command(correlationId = "run-1"))
        assertEquals(first.eventId, again.eventId)

        val restoredStore = InMemoryInstrumentWindowStore(16)
        val restoredStrategy = strategy()
        processor.restore(restoredStore, restoredStrategy, state)
        assertEquals(1, restoredStore.window("run-1", Instrument("SBER")).size)

        val failing = ProcessClosedCandle(
            store = InMemoryInstrumentWindowStore(16),
            strategy = strategy(),
            publisher = object : RecommendationPublisher {
                override fun publish(recommendation: Recommendation): Boolean = true
            },
            runState = object : ru.omsu.quietwater.application.port.outbound.RunStateStore by state {
                override fun findBySource(sourceEventId: String): Recommendation? = null
                override fun <T> transaction(body: (ru.omsu.quietwater.application.port.outbound.RunStateWork) -> T): T {
                    throw IllegalStateException("db down")
                }
            }
        )
        assertFailsWith<IllegalStateException> { failing.handle(command(sourceEventId = "evt-2", sequence = 2)) }

        val memoryOnly = ProcessClosedCandle(
            store = InMemoryInstrumentWindowStore(16),
            strategy = strategy(),
            publisher = object : RecommendationPublisher {
                override fun publish(recommendation: Recommendation): Boolean = true
            }
        )
        memoryOnly.publishPending()
        memoryOnly.handle(command(sourceEventId = "evt-3"))
    }

    @Test
    fun applicationModuleServesHealthWhenKafkaAddressIsPresent() = testApplication {
        val app = QuietWaterApplication(
            EnvConfig(
                config = ConfigFactory.load().resolve(),
                environment = mapOf(
                    "KAFKA_BOOTSTRAP_SERVERS" to "localhost:9092",
                    "KAFKA_SECURITY_PROTOCOL" to "PLAINTEXT",
                    "KAFKA_TOPIC" to "market.candle.internal"
                )
            )
        )
        application(app.module())
        assertEquals(HttpStatusCode.OK, client.get("/health").status)
    }

    private fun strategy(): StackedIntradayStrategy {
        return StackedIntradayStrategy(
            parameters = WalkForwardParameters(5, 3, 1, 4, 0.55, 3, 30, 70),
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
            )
        )
    }

    private fun command(
        sourceEventId: String = "evt-1",
        correlationId: String? = "run-1",
        sequence: Long = 1
    ): ClosedCandleCommand {
        return ClosedCandleCommand(
            sourceEventId = sourceEventId,
            correlationId = correlationId,
            candle = Candle(
                instrument = Instrument("SBER"),
                sequenceNumber = sequence,
                open = 10.0,
                high = 10.0,
                low = 10.0,
                close = 10.0,
                volume = 1.0,
                runId = "run-1"
            )
        )
    }
}
