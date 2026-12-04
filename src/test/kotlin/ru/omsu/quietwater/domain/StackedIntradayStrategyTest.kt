package ru.omsu.quietwater.domain

import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.candle.Instrument
import ru.omsu.quietwater.domain.expert.ExpertReading
import ru.omsu.quietwater.domain.expert.StackParameters
import ru.omsu.quietwater.domain.expert.TradingExpert
import ru.omsu.quietwater.domain.expert.RsiExpert
import ru.omsu.quietwater.domain.signal.Signal
import ru.omsu.quietwater.domain.strategy.StackedIntradayStrategy
import ru.omsu.quietwater.domain.walkforward.WalkForwardParameters
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StackedIntradayStrategyTest {

    private val rsi = RsiExpert(period = 3, oversold = 30, overbought = 70)

    @Test
    fun warmupHoldUntilTheDateHasEnoughCandles() {
        val decision = buyStrategy().decide(candles(listOf(10.0, 9.0), phase = "MAIN_SESSION"))

        assertEquals(Signal.HOLD, decision.signal)
        assertEquals(0.0, decision.confidence)
        assertEquals(0, decision.suggestedQuantity)
        assertTrue(decision.reason.contains("прогрев"))
        assertEquals("true", decision.metadata["warmup"])
        assertEquals("5", decision.metadata["minimumCandles"])
    }

    @Test
    fun rawBuyDuringTheExamStaysHold() {
        val decision = buyStrategy().decide(candles(BUY_PATH.take(6), phase = "MAIN_SESSION"))

        assertEquals(Signal.HOLD, decision.signal)
        assertEquals(0, decision.suggestedQuantity)
        assertTrue(decision.reason.contains("двух согласных"))
        assertFalse(decision.metadata.containsKey("positionEffect"))
    }

    @Test
    fun oneReadyRuleDoesNotOpenALong() {
        val decision = buyStrategy().decide(candles(BUY_PATH.take(10), phase = "MAIN_SESSION"))

        assertEquals(Signal.HOLD, decision.signal)
        assertEquals(0, decision.suggestedQuantity)
        assertTrue(decision.reason.contains("двух согласных"))
        assertFalse(decision.metadata.containsKey("positionEffect"))
    }

    @Test
    fun oneReadyRuleDoesNotOpenAShort() {
        val decision = sellStrategy().decide(candles(SELL_PATH.take(9), phase = "MAIN_SESSION"))

        assertEquals(Signal.HOLD, decision.signal)
        assertEquals(0, decision.suggestedQuantity)
        assertTrue(decision.reason.contains("двух согласных"))
    }

    @Test
    fun flatSeriesAfterTheExamIsHold() {
        val decision = buyStrategy().decide(candles(List(12) { 5.0 }, phase = "MAIN_SESSION"))

        assertEquals(Signal.HOLD, decision.signal)
        assertEquals(0, decision.suggestedQuantity)
        assertTrue(decision.reason.contains("модели не дали перевеса"))
    }

    @Test
    fun secondBuyDoesNotAddALot() {
        val trading = openingStrategy()
        val opened = trading.decide(candles(OPEN_PATH.take(10), phase = "MAIN_SESSION"))
        val repeated = trading.decide(candles(OPEN_PATH.take(11), phase = "MAIN_SESSION"))

        assertEquals(Signal.BUY, opened.signal)
        assertEquals(Signal.HOLD, repeated.signal)
        assertEquals("1", repeated.metadata["positionLots"])
        assertTrue(repeated.reason.contains("докупка"))
        assertFalse(repeated.metadata.containsKey("positionEffect"))
    }

    @Test
    fun sameCandleDoesNotOpenTwice() {
        val trading = openingStrategy()
        val history = candles(OPEN_PATH.take(10), phase = "MAIN_SESSION")

        val first = trading.decide(history)
        val second = trading.decide(history)

        assertEquals(Signal.BUY, first.signal)
        assertEquals(Signal.BUY, second.signal)
        assertEquals("1", second.metadata["positionLots"])
    }

    @Test
    fun positionClosesAfterTheHorizonWithoutReversal() {
        val trading = openingStrategy()
        trading.decide(candles(OPEN_PATH.take(10), phase = "MAIN_SESSION"))
        trading.decide(candles(OPEN_PATH.take(11), phase = "MAIN_SESSION"))
        val closed = trading.decide(candles(OPEN_PATH, phase = "MAIN_SESSION"))

        assertEquals(Signal.SELL, closed.signal)
        assertEquals(1, closed.suggestedQuantity)
        assertEquals("CLOSE", closed.metadata["positionEffect"])
        assertEquals("0", closed.metadata["targetPosition"])
        assertEquals("0", closed.metadata["positionLots"])
        assertEquals(1.0, closed.confidence)
        assertTrue(closed.reason.contains("закрытие"))
    }

    @Test
    fun outsideSessionDoesNotOpenAPosition() {
        val decision = buyStrategy().decide(candles(BUY_PATH.take(10), phase = StackedIntradayStrategy.PHASE_OUTSIDE))

        assertEquals(Signal.HOLD, decision.signal)
        assertEquals(0, decision.suggestedQuantity)
        assertTrue(decision.reason.contains("OUTSIDE_MAIN_SESSION"))
        assertFalse(decision.metadata.containsKey("positionEffect"))
    }

    @Test
    fun flattenClosesTheOpenLong() {
        val trading = openingStrategy()
        val opened = trading.decide(candles(OPEN_PATH.take(10), phase = "MAIN_SESSION"))
        val closed = trading.decide(
            candles(OPEN_PATH.take(11), phase = "MAIN_SESSION", lastPhase = StackedIntradayStrategy.PHASE_FLATTEN)
        )

        assertEquals(Signal.BUY, opened.signal)
        assertEquals(Signal.SELL, closed.signal)
        assertEquals("CLOSE", closed.metadata["positionEffect"])
        assertEquals("0", closed.metadata["targetPosition"])
        assertTrue(closed.reason.contains("FLATTEN"))
    }

    @Test
    fun failedExamBlocksALaterBuy() {
        val decision = buyStrategy().decide(
            candles(listOf(30.0, 20.0, 15.0, 12.0, 10.0, 11.0, 10.0, 9.0, 8.0, 8.5), phase = "MAIN_SESSION")
        )

        assertEquals(Signal.HOLD, decision.signal)
        assertTrue(decision.reason.contains("двух согласных"))
    }

    @Test
    fun signalUsesOnlyCandlesUpToTheCurrentOne() {
        val entry = candles(BUY_PATH.take(10), phase = "MAIN_SESSION")
        val beforeLast = buyStrategy().decide(entry.dropLast(1))
        val withLast = buyStrategy().decide(entry)

        assertEquals(Signal.HOLD, beforeLast.signal)
        assertEquals(Signal.HOLD, withLast.signal)
        assertEquals(Signal.HOLD, rsi.read(entry.dropLast(1)).signal)
        assertEquals(Signal.BUY, rsi.read(entry).signal)
    }

    @Test
    fun candleBeforeThePreviousOneStaysDegraded() {
        val ordered = candles(listOf(10.0, 11.0, 12.0), phase = "MAIN_SESSION")
        val backwards = ordered.dropLast(1) + ordered.last().copy(sequenceNumber = 1)

        val decision = buyStrategy().decide(backwards)

        assertEquals(Signal.HOLD, decision.signal)
        assertEquals("DEGRADED", decision.dataQuality)
        assertTrue(decision.reason.contains("раньше"))
        assertFalse(decision.metadata.containsKey("positionEffect"))
    }

    @Test
    fun stopClosesTheOpenLongAtTheCandleClose() {
        val trading = armedStrategy(stop = 14.0, target = 30.0)
        val opened = trading.decide(candles(OPEN_PATH.take(10), phase = "MAIN_SESSION"))
        val closed = trading.decide(candles(OPEN_PATH.take(11), phase = "MAIN_SESSION"))

        assertEquals(Signal.BUY, opened.signal)
        assertEquals(Signal.SELL, closed.signal)
        assertEquals("CLOSE", closed.metadata["positionEffect"])
        assertEquals("0", closed.metadata["targetPosition"])
        assertTrue(closed.reason.contains("стоп"))
    }

    @Test
    fun targetClosesTheOpenLongWithoutReversal() {
        val trading = armedStrategy(stop = 1.0, target = 12.5)
        trading.decide(candles(OPEN_PATH.take(10), phase = "MAIN_SESSION"))
        val closed = trading.decide(candles(OPEN_PATH.take(11), phase = "MAIN_SESSION"))

        assertEquals(Signal.SELL, closed.signal)
        assertEquals("CLOSE", closed.metadata["positionEffect"])
        assertTrue(closed.reason.contains("тейк"))
    }

    @Test
    fun shortClosesAfterTheHorizonByBuying() {
        val trading = shortStrategy()
        val opened = trading.decide(candles(SHORT_PATH.take(10), phase = "MAIN_SESSION"))
        val held = trading.decide(candles(SHORT_PATH.take(11), phase = "MAIN_SESSION"))
        val closed = trading.decide(candles(SHORT_PATH, phase = "MAIN_SESSION"))

        assertEquals(Signal.SELL, opened.signal)
        assertEquals(Signal.HOLD, held.signal)
        assertTrue(held.reason.contains("докупка"))
        assertEquals(Signal.BUY, closed.signal)
        assertEquals("CLOSE", closed.metadata["positionEffect"])
        assertEquals("0", closed.metadata["targetPosition"])
        assertEquals(1, closed.suggestedQuantity)
    }

    @Test
    fun anotherTradingDateDoesNotInheritTheExam() {
        val weekend = candles(listOf(1.0, 1.0), tradingDate = "2026-04-04", phase = "OUTSIDE_MAIN_SESSION")
        val monday = candles(BUY_PATH.take(10), tradingDate = "2026-04-06", phase = "MAIN_SESSION")

        val decision = buyStrategy().decide(weekend + monday)

        assertEquals(Signal.HOLD, decision.signal)
        assertEquals("2026-04-06", decision.metadata["tradingDate"])
    }

    private fun armedStrategy(stop: Double, target: Double): StackedIntradayStrategy {
        val signals = List(OPEN_PATH.size) { index ->
            if (index == 1 || index == 4 || index == 9) Signal.BUY else Signal.HOLD
        }
        return strategy(horizon = 2, passThreshold = 0.5, experts = listOf("rsi", "vwap", "trend", "three-soldiers").map { name ->
            ArmedExpert(name, signals, armedIndex = 9, stop = stop, target = target)
        })
    }

    private fun shortStrategy(): StackedIntradayStrategy {
        val signals = List(SHORT_PATH.size) { index ->
            if (index == 1 || index == 4 || index == 9) Signal.SELL else Signal.HOLD
        }
        return strategy(horizon = 2, passThreshold = 0.5, experts = listOf(
            ScriptedExpert("rsi", signals),
            ScriptedExpert("vwap", signals),
            ScriptedExpert("trend", signals),
            ScriptedExpert("three-soldiers", signals)
        ))
    }

    private fun openingStrategy(): StackedIntradayStrategy {
        val signals = List(OPEN_PATH.size) { index ->
            if (index == 1 || index == 4 || index == 9) Signal.BUY else Signal.HOLD
        }
        return strategy(horizon = 2, passThreshold = 0.5, experts = listOf(
            ScriptedExpert("rsi", signals),
            ScriptedExpert("vwap", signals),
            ScriptedExpert("trend", signals),
            ScriptedExpert("three-soldiers", signals)
        ))
    }

    private fun buyStrategy(): StackedIntradayStrategy {
        return strategy(horizon = 2, passThreshold = 0.5)
    }

    private fun sellStrategy(): StackedIntradayStrategy {
        return strategy(horizon = 1, passThreshold = 0.55)
    }

    private fun strategy(
        horizon: Int,
        passThreshold: Double,
        experts: List<TradingExpert>? = null
    ): StackedIntradayStrategy {
        return StackedIntradayStrategy(
            parameters = WalkForwardParameters(
                learnSize = 5,
                examSize = 3,
                horizon = horizon,
                scoreWindow = 4,
                passThreshold = passThreshold,
                rsiPeriod = 3,
                rsiOversold = 30,
                rsiOverbought = 70
            ),
            stackParameters = quietStack(),
            experts = experts
        )
    }

    private fun quietStack(): StackParameters {
        return StackParameters(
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
    }

    private fun candles(
        closes: List<Double>,
        tradingDate: String = "2026-04-01",
        phase: String,
        lastPhase: String = phase
    ): List<Candle> {
        val instrument = Instrument("SBER")
        return closes.mapIndexed { index, close ->
            Candle(
                instrument = instrument,
                sequenceNumber = index.toLong() + 1,
                open = close,
                high = close,
                low = close,
                close = close,
                volume = 1.0,
                runId = "run-1",
                candleTime = "2026-04-01T08:00:00Z",
                tradingDate = tradingDate,
                sessionPhase = if (index == closes.lastIndex) lastPhase else phase
            )
        }
    }

    private class ArmedExpert(
        override val name: String,
        private val signals: List<Signal>,
        private val armedIndex: Int,
        private val stop: Double,
        private val target: Double
    ) : TradingExpert {
        override val minimumCandles: Int = 1

        override fun read(series: List<Candle>): ExpertReading {
            val armed = series.lastIndex == armedIndex
            return ExpertReading(
                name = name,
                signal = signals[series.lastIndex],
                ready = true,
                stop = if (armed) stop else null,
                target = if (armed) target else null
            )
        }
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

    companion object {
        val BUY_PATH: List<Double> = listOf(30.0, 20.0, 15.0, 12.0, 10.0, 11.0, 10.2, 11.2, 9.7, 10.0, 10.3, 8.8)
        val SELL_PATH: List<Double> = listOf(2.0, 5.0, 10.0, 18.0, 30.0, 40.0, 39.0, 38.0, 37.0, 36.0)
        val OPEN_PATH: List<Double> = listOf(10.0, 10.0, 10.0, 11.0, 11.0, 11.0, 12.0, 12.0, 12.0, 13.0, 13.0, 13.0)
        val SHORT_PATH: List<Double> = listOf(13.0, 13.0, 12.0, 12.0, 12.0, 11.0, 11.0, 11.0, 10.0, 10.0, 10.0, 9.0)
    }
}
