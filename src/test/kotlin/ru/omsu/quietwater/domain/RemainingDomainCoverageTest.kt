package ru.omsu.quietwater.domain

import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.candle.Instrument
import ru.omsu.quietwater.domain.expert.ExpertReading
import ru.omsu.quietwater.domain.expert.StackParameters
import ru.omsu.quietwater.domain.expert.TradingExpert
import ru.omsu.quietwater.domain.expert.TrendExpert
import ru.omsu.quietwater.domain.signal.Signal
import ru.omsu.quietwater.domain.strategy.StackedIntradayStrategy
import ru.omsu.quietwater.domain.walkforward.Phase
import ru.omsu.quietwater.domain.walkforward.WalkForwardParameters
import ru.omsu.quietwater.domain.walkforward.WalkForwardPolicy
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RemainingDomainCoverageTest {

    @Test
    fun walkForwardTradesHaltsAndRejectsEmptyExam() {
        val buyTrade = dated(
            listOf(10.0, 9.7, 10.0, 9.7, 8.9, 7.7, 8.0, 9.2, 9.7, 8.9, 7.7, 6.5, 5.3, 4.1, 2.9, 3.4, 4.6)
        )
        val traded = WalkForwardPolicy(walk()).decide(buyTrade)
        assertEquals(Phase.TRADE, traded.phase, "$traded")
        assertTrue(traded.examPassed, "$traded")
        assertEquals(Signal.BUY, traded.signal, "$traded")
        assertTrue(traded.reason.contains("сетап"), traded.reason)

        val sellTrade = dated(
            listOf(10.0, 10.3, 11.1, 12.3, 12.0, 11.7, 10.9, 10.6, 11.4, 12.6, 13.1, 14.3, 13.1, 12.8, 14.0, 15.2, 14.7)
        )
        val sold = WalkForwardPolicy(walk()).decide(sellTrade)
        assertEquals(Phase.TRADE, sold.phase, "$sold")
        assertEquals(Signal.SELL, sold.signal, "$sold")

        val gapped = WalkForwardPolicy(walk()).decide(
            buyTrade.dropLast(1) + buyTrade.last().copy(sequenceNumber = buyTrade.last().sequenceNumber + 3)
        )
        assertEquals(Phase.TRADE, gapped.phase, "$gapped")
        assertEquals(Signal.HOLD, gapped.signal, "$gapped")
        assertEquals(WalkForwardPolicy.QUALITY_GAP, gapped.dataQuality)

        val emptyExam = WalkForwardPolicy(walk()).decide(dated(List(12) { 10.0 }))
        assertFalse(emptyExam.examPassed, "$emptyExam")
        assertEquals(Phase.HALT, emptyExam.phase, "$emptyExam")

        val weakScore = dated(listOf(10.0, 9.0, 8.0, 7.0, 6.0, 6.5, 7.2, 7.8, 6.8, 5.8, 4.8, 5.6))
        val haltPolicy = WalkForwardPolicy(walk())
        val below = haltPolicy.decide(weakScore)
        assertTrue(below.examPassed, "$below")
        if (below.phase == Phase.TRADE && below.reason.contains("порога")) {
            val halted = haltPolicy.decide(
                weakScore + weakScore.last().copy(
                    sequenceNumber = weakScore.last().sequenceNumber + 1,
                    close = weakScore.last().close + 0.2,
                    high = weakScore.last().close + 0.2
                )
            )
            assertEquals(Phase.HALT, halted.phase, "$halted")
        }
        val failedExam = WalkForwardPolicy(walk()).decide(
            dated(listOf(10.0, 9.0, 8.0, 7.0, 6.0, 6.5, 6.0, 5.4, 5.0, 4.6, 4.2, 3.9))
        )
        assertTrue(!failedExam.examPassed || failedExam.phase == Phase.HALT, "$failedExam")
        if (failedExam.phase == Phase.TRADE) {
            assertTrue(failedExam.reason.contains("экзамен") || failedExam.reason.contains("сетап") || failedExam.reason.contains("порога"))
        }
    }

    @Test
    fun trendMacdHoldAndStrategyTakeProfitAreReached() {
        val trend = TrendExpert(stack())
        val flatFive = (0 until 16).map { index ->
            candle(close = 10.0).copy(sequenceNumber = index.toLong() + 1, timeframe = "5m")
        }
        val hold = trend.read(flatFive)
        assertTrue(hold.ready)
        assertEquals(Signal.HOLD, hold.signal)

        val longStrategy = trading()
        val rising = dated((0 until 24).map { 10.0 + it * 0.4 })
        var openedAt = -1
        for (size in 1..rising.size) {
            if (longStrategy.decide(rising.take(size)).signal == Signal.BUY) {
                openedAt = size
                break
            }
        }
        assertTrue(openedAt > 0)
        val opened = rising.take(openedAt)
        val last = opened.last()
        val target = longStrategy.offeredTarget ?: (last.close + 1)
        val stop = longStrategy.offeredStop ?: (last.close - 1)
        val heldBar = opened + candle(close = last.close + 0.1).copy(
            sequenceNumber = last.sequenceNumber + 1,
            high = minOf(target - 0.1, last.close + 0.2),
            low = stop + 0.1,
            tradingDate = "2026-04-01",
            sessionPhase = "MAIN_SESSION"
        )
        longStrategy.decide(heldBar)
        val closed = longStrategy.decide(
            heldBar + candle(close = last.close + 0.2).copy(
                sequenceNumber = last.sequenceNumber + 2,
                high = target + 0.5,
                low = stop + 0.1,
                tradingDate = "2026-04-01",
                sessionPhase = "MAIN_SESSION"
            )
        )
        assertTrue(closed.reason.contains("тейк"), closed.reason)

        val shortStrategy = trading(short = true)
        val falling = dated((0 until 24).map { 30.0 - it * 0.4 })
        var shortAt = -1
        for (size in 1..falling.size) {
            if (shortStrategy.decide(falling.take(size)).signal == Signal.SELL) {
                shortAt = size
                break
            }
        }
        assertTrue(shortAt > 0)
        val shortOpened = falling.take(shortAt)
        val shortLast = shortOpened.last()
        val shortTarget = shortStrategy.offeredTarget ?: (shortLast.close - 1)
        val shortStop = shortStrategy.offeredStop ?: (shortLast.close + 1)
        val shortHeld = shortOpened + candle(close = shortLast.close - 0.1).copy(
            sequenceNumber = shortLast.sequenceNumber + 1,
            high = shortStop - 0.1,
            low = maxOf(shortTarget + 0.1, shortLast.close - 0.2),
            tradingDate = "2026-04-01",
            sessionPhase = "MAIN_SESSION"
        )
        shortStrategy.decide(shortHeld)
        val shortClosed = shortStrategy.decide(
            shortHeld + candle(close = shortLast.close - 0.2).copy(
                sequenceNumber = shortLast.sequenceNumber + 2,
                high = shortStop - 0.1,
                low = shortTarget - 0.5,
                tradingDate = "2026-04-01",
                sessionPhase = "MAIN_SESSION"
            )
        )
        assertTrue(shortClosed.reason.contains("тейк"), shortClosed.reason)

        val againstSell = trading(trendFilter = true, trendPeriod = 3, short = true)
        val sellAgainstTrend = dated((0 until 20).map { 30.0 - it * 0.4 } + listOf(29.0))
        againstSell.decide(sellAgainstTrend)
    }

    private fun trading(trendFilter: Boolean = false, trendPeriod: Int = 3, short: Boolean = false): StackedIntradayStrategy {
        val side = if (short) Signal.SELL else Signal.BUY
        val signals = List(40) { index -> if (index < 2) Signal.HOLD else side }
        return StackedIntradayStrategy(
            parameters = WalkForwardParameters(5, 3, 2, 4, 0.55, 3, 30, 70),
            stackParameters = stack(emaTrendPeriod = trendPeriod, minResolved = 1),
            experts = listOf(
                FixedExpert("rsi", signals, stop = if (short) 40.0 else 1.0, target = if (short) 1.0 else 80.0),
                FixedExpert("vwap", signals, stop = if (short) 40.0 else 1.0, target = if (short) 1.0 else 80.0)
            ),
            minCamps = 1,
            trendFilter = trendFilter
        )
    }

    private fun walk(): WalkForwardParameters {
        return WalkForwardParameters(5, 3, 1, 4, 0.55, 3, 30, 70)
    }

    private fun stack(
        minResolved: Int = 1,
        emaTrendPeriod: Int = 3
    ): StackParameters {
        return StackParameters(
            emaPeriod = 3,
            emaFastPeriod = 3,
            bollingerPeriod = 3,
            bollingerMultiplier = 2.0,
            macdFast = 3,
            macdSlow = 5,
            macdSignal = 3,
            higherFactor = 5,
            higherEmaPeriod = 3,
            volumeLookback = 3,
            rangeLookback = 3,
            minResolved = minResolved,
            dojiBodyRatio = 0.1,
            vwapBand = 2.0,
            vwapMinimum = 5,
            squeezeLookback = 3,
            squeezeRatio = 0.5,
            emaTrendPeriod = emaTrendPeriod,
            grabLookback = 3
        )
    }

    private fun dated(closes: List<Double>): List<Candle> {
        return closes.mapIndexed { index, close ->
            candle(close = close).copy(
                sequenceNumber = index.toLong() + 1,
                tradingDate = "2026-04-01",
                sessionPhase = "MAIN_SESSION"
            )
        }
    }

    private fun candle(close: Double): Candle {
        return Candle(
            instrument = Instrument("SBER"),
            sequenceNumber = 1,
            open = close,
            high = close,
            low = close,
            close = close,
            volume = 1.0,
            runId = "run"
        )
    }

    private class FixedExpert(
        override val name: String,
        private val signals: List<Signal>,
        private val stop: Double?,
        private val target: Double?
    ) : TradingExpert {
        override val minimumCandles: Int = 1
        override fun read(series: List<Candle>): ExpertReading {
            val signal = signals.getOrElse(series.lastIndex) { Signal.HOLD }
            return ExpertReading(name = name, signal = signal, ready = true, stop = stop, target = target)
        }
    }
}
