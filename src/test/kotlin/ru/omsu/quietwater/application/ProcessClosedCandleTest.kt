package ru.omsu.quietwater.application

import ru.omsu.quietwater.adapter.persistence.InMemoryInstrumentWindowStore
import ru.omsu.quietwater.application.candle.ClosedCandleCommand
import ru.omsu.quietwater.application.candle.ProcessClosedCandle
import ru.omsu.quietwater.application.port.outbound.RecommendationPublisher
import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.candle.Instrument
import ru.omsu.quietwater.domain.recommendation.Recommendation
import ru.omsu.quietwater.domain.expert.StackParameters
import ru.omsu.quietwater.domain.signal.Signal
import ru.omsu.quietwater.domain.strategy.StackedIntradayStrategy
import ru.omsu.quietwater.domain.walkforward.WalkForwardParameters
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProcessClosedCandleTest {

    @Test
    fun acceptedCandleBecomesOneHoldRecommendation() {
        val published = mutableListOf<Recommendation>()
        var ticks = 0L
        val useCase = ProcessClosedCandle(
            store = InMemoryInstrumentWindowStore(maxCandlesPerInstrument = 32),
            strategy = StackedIntradayStrategy(
                parameters = WalkForwardParameters(
                    learnSize = 5,
                    examSize = 3,
                    horizon = 1,
                    scoreWindow = 4,
                    passThreshold = 0.55,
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
                )
            ),
            publisher = object : RecommendationPublisher {
                override fun publish(recommendation: Recommendation): Boolean {
                    published += recommendation
                    return true
                }
            },
            nanoTime = {
                ticks += 5_000_000L
                ticks
            }
        )

        val recommendation = useCase.handle(
            ClosedCandleCommand(
                sourceEventId = "evt-1",
                correlationId = "run-1",
                candle = Candle(
                    instrument = Instrument("MOEX"),
                    sequenceNumber = 0,
                    open = 10.0,
                    high = 10.0,
                    low = 10.0,
                    close = 10.0,
                    volume = 1.0,
                    runId = "run-1"
                )
            )
        )

        assertEquals(1, published.size)
        assertEquals("evt-1", recommendation.sourceEventId)
        assertEquals("run-1", recommendation.correlationId)
        assertEquals("run-1", recommendation.runId)
        assertEquals(0L, recommendation.sequenceNumber)
        assertEquals(Signal.HOLD, recommendation.signal)
        assertEquals(0.0, recommendation.confidence)
        assertEquals(0, recommendation.suggestedQuantity)
        assertEquals("OK", recommendation.dataQuality)
        assertTrue(recommendation.reason.contains("прогрев"))
        assertEquals("true", recommendation.metadata["warmup"])
        assertTrue(recommendation.confidence in 0.0..1.0)
        assertEquals(5L, recommendation.processingTimeMs)
    }
}
