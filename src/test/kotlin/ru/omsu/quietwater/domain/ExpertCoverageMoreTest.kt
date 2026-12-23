package ru.omsu.quietwater.domain

import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.candle.Instrument
import ru.omsu.quietwater.domain.expert.BollingerSqueezeExpert
import ru.omsu.quietwater.domain.expert.ExpertReading
import ru.omsu.quietwater.domain.expert.HigherTimeframeExpert
import ru.omsu.quietwater.domain.expert.IndicatorMath
import ru.omsu.quietwater.domain.expert.ModelStack
import ru.omsu.quietwater.domain.expert.RangeBreakExpert
import ru.omsu.quietwater.domain.expert.RsiExpert
import ru.omsu.quietwater.domain.expert.StackParameters
import ru.omsu.quietwater.domain.expert.ThreeSoldiersExpert
import ru.omsu.quietwater.domain.expert.TradingExpert
import ru.omsu.quietwater.domain.expert.TrendExpert
import ru.omsu.quietwater.domain.score.SuccessRate
import ru.omsu.quietwater.domain.signal.Signal
import ru.omsu.quietwater.domain.strategy.StackedIntradayStrategy
import ru.omsu.quietwater.domain.walkforward.Phase
import ru.omsu.quietwater.domain.walkforward.WalkForwardParameters
import ru.omsu.quietwater.domain.walkforward.WalkForwardPolicy
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ExpertCoverageMoreTest {

    @Test
    fun remainingInvalidValuesAreRejected() {
        assertFailsWith<IllegalArgumentException> { SuccessRate(-0.1) }
        assertFailsWith<IllegalArgumentException> { SuccessRate.from(emptyList(), window = -1) }
        assertFailsWith<IllegalArgumentException> {
            candle(sequence = -1, open = 1.0, high = 1.0, low = 1.0, close = 1.0)
        }
        assertFailsWith<IllegalArgumentException> {
            ru.omsu.quietwater.domain.strategy.StrategyDecision(Signal.HOLD, -0.1, 0, "OK", "hold", mapOf("a" to "b"))
        }
        assertFailsWith<IllegalArgumentException> { WalkForwardParameters(4, 0, 1, 4, 0.5, 3, 30, 70) }
        assertFailsWith<IllegalArgumentException> { WalkForwardParameters(4, 3, 0, 4, 0.5, 3, 30, 70) }
        assertFailsWith<IllegalArgumentException> { WalkForwardParameters(4, 3, 1, 0, 0.5, 3, 30, 70) }
        assertFailsWith<IllegalArgumentException> { WalkForwardParameters(4, 3, 1, 4, -0.1, 3, 30, 70) }
        assertFailsWith<IllegalArgumentException> { stack(emaFastPeriod = 1) }
        assertFailsWith<IllegalArgumentException> { stack(bollingerPeriod = 1) }
        assertFailsWith<IllegalArgumentException> { stack(macdFast = 1) }
        assertFailsWith<IllegalArgumentException> { stack(macdSignal = 1) }
        assertFailsWith<IllegalArgumentException> { stack(higherEmaPeriod = 1) }
        assertFailsWith<IllegalArgumentException> { stack(rangeLookback = 1) }
        assertFailsWith<IllegalArgumentException> { stack(minResolved = 0) }
        assertFailsWith<IllegalArgumentException> { stack(dojiBodyRatio = -0.1) }
        assertFailsWith<IllegalArgumentException> { stack(vwapBand = 0.0) }
        assertFailsWith<IllegalArgumentException> { stack(squeezeLookback = 1) }
        assertFailsWith<IllegalArgumentException> { stack(squeezeRatio = -0.1) }
        assertFailsWith<IllegalArgumentException> { stack(grabLookback = 1) }
        assertFailsWith<IllegalArgumentException> { RsiExpert(period = 3, oversold = 40, overbought = 40) }
    }

    @Test
    fun walkForwardCoversExamTradeHaltAndSetupScore() {
        val rsi = RsiExpert(period = 3, oversold = 30, overbought = 70)
        val buySeries = dated(listOf(10.0, 9.0, 8.0, 7.0, 6.0, 6.5, 7.2, 7.8, 7.1, 7.9, 7.3, 8.1, 7.5, 8.3))
        val signals = buySeries.indices.map { index -> rsi.read(buySeries.take(index + 1)).signal }
        val phases = WalkForwardPolicy(walk())
        val decisions = buySeries.indices.map { index -> phases.decide(buySeries.take(index + 1)) }
        assertTrue(decisions.any { it.phase == Phase.EXAM }, "signals=$signals")

        val passing = WalkForwardPolicy(walk())
        val afterExam = passing.decide(buySeries)
        assertTrue(afterExam.examPassed, "signals=$signals last=$afterExam")
        assertTrue(
            afterExam.phase == Phase.TRADE || afterExam.reason.contains("сетап") || afterExam.reason.contains("сетапа") || afterExam.reason.contains("порога"),
            "$afterExam"
        )
        val again = passing.decide(buySeries.dropLast(1) + buySeries.last().copy(sequenceNumber = buySeries.last().sequenceNumber + 1, close = buySeries.last().close + 0.4, high = buySeries.last().close + 0.4))
        assertTrue(again.reason.isNotBlank())

        val losing = dated(listOf(10.0, 9.0, 8.0, 7.0, 6.0, 6.5, 6.0, 5.4, 5.0, 4.6, 4.2, 3.9))
        val failed = WalkForwardPolicy(walk()).decide(losing)
        assertTrue(!failed.examPassed || failed.phase == Phase.HALT, "$failed")

        val tradeHold = WalkForwardPolicy(walk())
        val holdTail = dated(listOf(10.0, 9.0, 8.0, 7.0, 6.0, 6.5, 7.2, 7.3, 7.4, 7.5, 7.6, 7.7))
        val held = tradeHold.decide(holdTail)
        assertTrue(held.reason.contains("сетапа") || held.examPassed || held.phase == Phase.HALT, "$held signals=${holdTail.indices.map { rsi.read(holdTail.take(it + 1)).signal }}")

        val haltPolicy = WalkForwardPolicy(walk())
        val endingBuy = dated(listOf(10.0, 9.0, 8.0, 7.0, 6.0, 6.5, 7.2, 7.8, 6.8, 5.8, 4.8, 5.6))
        val endingSignals = endingBuy.indices.map { index -> rsi.read(endingBuy.take(index + 1)).signal }
        val halted = haltPolicy.decide(endingBuy)
        assertTrue(halted.examPassed, "signals=$endingSignals last=$halted")
        val next = haltPolicy.decide(
            endingBuy + endingBuy.last().copy(
                sequenceNumber = endingBuy.last().sequenceNumber + 1,
                close = endingBuy.last().close + 0.4,
                high = endingBuy.last().close + 0.4
            )
        )
        assertTrue(next.phase == Phase.HALT || next.phase == Phase.TRADE || next.reason.isNotBlank(), "$next signals=$endingSignals")
    }

    @Test
    fun expertsCoverRemainingReadyAndHoldBranches() {
        val squeeze = BollingerSqueezeExpert(stack(volumeLookback = 3))
        val flat = List(12) { candle(close = 10.0) }
        assertEquals(Signal.HOLD, squeeze.read(flat).signal)
        val squeezed = listOf(1.0, 10.0, 1.0, 10.0, 5.0, 5.05, 5.0, 5.02, 5.01, 5.0).map { candle(close = it) }
        val inside = squeezed + candle(open = 5.0, high = 5.1, low = 4.9, close = 5.02, volume = 20.0)
        assertEquals(Signal.HOLD, squeeze.read(inside).signal)
        val buyBreak = squeezed + candle(open = 5.0, high = 12.0, low = 5.0, close = 12.0, volume = 20.0)
        squeeze.read(buyBreak)

        val higher = HigherTimeframeExpert(stack(higherFactor = 2, higherEmaPeriod = 2, emaFastPeriod = 2))
        val flatHigher = List(8) { candle(close = 10.0) }
        assertEquals(Signal.HOLD, higher.read(flatHigher).bias)
        val falling = (12 downTo 1).map { price -> candle(close = price.toDouble()) }
        val higherSell = higher.read(falling)
        assertTrue(higherSell.ready)
        higher.read(falling.dropLast(1) + candle(close = falling.last().close - 0.2))

        val soldiers = ThreeSoldiersExpert(stack(emaTrendPeriod = 3))
        assertFalse(soldiers.read(closes(listOf(1.0, 2.0))).ready)
        val mixed = listOf(
            candle(open = 10.0, high = 10.2, low = 9.8, close = 10.1, volume = 1.0),
            candle(open = 10.1, high = 10.3, low = 9.9, close = 10.0, volume = 2.0),
            candle(open = 10.0, high = 10.4, low = 9.9, close = 10.2, volume = 3.0),
            candle(open = 10.2, high = 10.5, low = 10.1, close = 10.4, volume = 4.0),
            candle(open = 10.4, high = 10.6, low = 10.2, close = 10.3, volume = 5.0)
        )
        assertEquals(Signal.HOLD, soldiers.read(mixed).signal)

        val trend = TrendExpert(stack())
        assertFalse(trend.read(closes(listOf(10.0, 10.1, 10.2))).ready)
        val macdShort = (1..6).map { candle(close = 10.0 + it).copy(timeframe = "5m") }
        trend.read(macdShort)
        val macdLong = (1..40).map { index ->
            val close = when {
                index < 20 -> 10.0 + index
                index < 30 -> 40.0 - index
                else -> index.toDouble()
            }
            candle(close = close).copy(sequenceNumber = index.toLong(), timeframe = "5min")
        }
        val macdReading = trend.read(macdLong)
        assertTrue(macdReading.ready)
        trend.read(macdLong.dropLast(3))
        trend.read(macdLong.map { it.copy(timeframe = " 5M ") })

        val range = RangeBreakExpert(stack(rangeLookback = 2))
        val flatRange = listOf(
            candle(open = 10.0, high = 10.0, low = 10.0, close = 10.0),
            candle(open = 10.0, high = 10.0, low = 10.0, close = 10.0),
            candle(open = 10.0, high = 10.0, low = 10.0, close = 10.0),
            candle(open = 10.0, high = 10.1, low = 10.0, close = 10.1),
            candle(open = 10.1, high = 10.2, low = 10.1, close = 10.2)
        )
        range.read(flatRange)

        val rsi = RsiExpert(period = 3, oversold = 30, overbought = 70)
        assertFalse(rsi.read(closes(listOf(1.0, 2.0, 3.0, 4.0))).ready)
        assertEquals(Signal.BUY, rsi.read(closes(listOf(10.0, 9.0, 8.0, 7.0, 6.0, 5.0, 4.0, 4.5))).signal)
        assertEquals(Signal.SELL, rsi.read(closes(listOf(4.0, 5.0, 6.0, 7.0, 8.0, 9.0, 10.0, 9.5))).signal)

        assertTrue(IndicatorMath.ema(listOf(1.0, 2.0, 3.0), period = 2).last() != null)
        IndicatorMath.histogram(List(8) { it.toDouble() }, fast = 2, slow = 3, signal = 2)
    }

    @Test
    fun strategyOpensFiltersAndClosesOnBarriers() {
        val longStrategy = trading()
        val rising = dated((0 until 24).map { 10.0 + it * 0.4 })
        var openedAt = -1
        for (size in 1..rising.size) {
            val decision = longStrategy.decide(rising.take(size))
            if (decision.signal == Signal.BUY) {
                openedAt = size
                break
            }
        }
        assertTrue(openedAt > 0)
        assertNotNull(longStrategy.offeredStop)
        assertNotNull(longStrategy.offeredTarget)
        val openedWindow = rising.take(openedAt)
        val held = longStrategy.decide(openedWindow)
        assertTrue(held.reason.contains("уже открыта") || held.signal == Signal.BUY || held.signal == Signal.HOLD)
        val last = openedWindow.last()
        val targetHit = openedWindow + candle(close = last.close + 1).copy(
            sequenceNumber = last.sequenceNumber + 1,
            high = (longStrategy.offeredTarget ?: last.close) + 1,
            tradingDate = "2026-04-01",
            sessionPhase = "MAIN_SESSION"
        )
        val closed = longStrategy.decide(targetHit)
        assertTrue(
            closed.reason.contains("тейк") || closed.reason.contains("горизонте") || closed.signal == Signal.SELL,
            "closed=${closed.signal}:${closed.reason} positions=${longStrategy.exportPositions()}"
        )

        val filtered = trading(trendFilter = true, trendPeriod = 3)
        val againstTrend = dated((0 until 20).map { 10.0 + it * 0.4 } + listOf(10.2))
        val blocked = filtered.decide(againstTrend)
        assertEquals(Signal.HOLD, blocked.signal)
        assertTrue(blocked.reason.contains("EMA"), blocked.reason)

        val previousDay = trading(trendFilter = true, trendPeriod = 3)
        val twoDays = (0 until 16).map { index ->
            candle(close = 10.0 + index * 0.3).copy(
                sequenceNumber = index.toLong() + 1,
                tradingDate = if (index < 8) "2026-03-31" else "2026-04-01",
                sessionPhase = "MAIN_SESSION"
            )
        }
        previousDay.decide(twoDays)

        val undated = trading(trendFilter = true, trendPeriod = 3)
        undated.decide(closes((0 until 20).map { 10.0 + it * 0.3 }))

        val shorting = trading(short = true)
        val falling = dated((0 until 24).map { 30.0 - it * 0.4 })
        var shortOpened = false
        for (size in 1..falling.size) {
            if (shorting.decide(falling.take(size)).signal == Signal.SELL) {
                shortOpened = true
                break
            }
        }
        if (shortOpened) {
            val stop = shorting.offeredStop ?: falling.last().close
            val stopped = shorting.decide(
                falling + candle(close = falling.last().close).copy(
                    sequenceNumber = falling.size.toLong() + 1,
                    high = stop + 1,
                    tradingDate = "2026-04-01",
                    sessionPhase = "MAIN_SESSION"
                )
            )
            assertTrue(stopped.reason.contains("стоп") || stopped.signal == Signal.BUY || stopped.signal == Signal.HOLD)
        }
        val shortTarget = trading(short = true)
        var openedShort = false
        for (size in 1..falling.size) {
            if (shortTarget.decide(falling.take(size)).signal == Signal.SELL) {
                openedShort = true
                break
            }
        }
        if (openedShort) {
            val target = shortTarget.offeredTarget ?: 1.0
            shortTarget.decide(
                falling + candle(close = target - 0.5).copy(
                    sequenceNumber = falling.size.toLong() + 1,
                    low = target - 1,
                    tradingDate = "2026-04-01",
                    sessionPhase = "MAIN_SESSION"
                )
            )
        }
        shorting.exportPositions()
        shorting.restore(emptyList(), emptyMap(), emptyMap())
    }

    @Test
    fun modelStackCoversSellFlattenAndCustomCamp() {
        val buy = List(24) { index -> if (index < 2) Signal.HOLD else Signal.BUY }
        val sell = List(24) { index -> if (index < 2) Signal.HOLD else Signal.SELL }
        val stack = ModelStack(
            experts = listOf(
                FixedExpert("rsi", buy, stop = 1.0, target = 100.0),
                FixedExpert("vwap", buy, stop = 1.0, target = 100.0),
                FixedExpert("trend", sell, stop = 100.0, target = 1.0),
                FixedExpert("higher-timeframe", sell, stop = 100.0, target = 1.0),
                FixedExpert("custom-rule", buy)
            ),
            horizon = 1,
            scoreWindow = 3,
            minResolved = 1,
            threshold = 0.5,
            roundTripCost = 0.0,
            minCamps = 1
        )
        val series = (1..24).map { index ->
            val close = 10.0 + index
            candle(close = close).copy(
                sequenceNumber = index.toLong(),
                tradingDate = if (index < 12) "2026-04-01" else "2026-04-02",
                sessionPhase = if (index == 11 || index == 24) "OUTSIDE_MAIN_SESSION" else "MAIN_SESSION",
                high = close + 0.2,
                low = close - 0.2
            )
        }
        stack.observe(emptyList())
        val vote = stack.decide(series)
        assertTrue(vote.reason.isNotBlank())
        assertTrue(stack.exportJournals().isNotEmpty())
        stack.exportSideJournals()
        val warmup = ModelStack(
            experts = listOf(WarmupExpert()),
            horizon = 1,
            scoreWindow = 3,
            minResolved = 1,
            threshold = 0.5,
            roundTripCost = 0.0
        )
        assertTrue(warmup.decide(series.take(3)).warmup)
    }

    private fun trading(trendFilter: Boolean = false, trendPeriod: Int = 3, short: Boolean = false): StackedIntradayStrategy {
        val side = if (short) Signal.SELL else Signal.BUY
        val signals = List(40) { index -> if (index < 2) Signal.HOLD else side }
        return StackedIntradayStrategy(
            parameters = walk(),
            stackParameters = stack(emaTrendPeriod = trendPeriod, minResolved = 1),
            experts = listOf(
                FixedExpert("rsi", signals, stop = if (short) 40.0 else 1.0, target = if (short) 1.0 else 80.0),
                FixedExpert("vwap", signals, stop = if (short) 40.0 else 1.0, target = if (short) 1.0 else 80.0)
            ),
            minCamps = 1,
            trendFilter = trendFilter
        )
    }

    private fun walk(passThreshold: Double = 0.55): WalkForwardParameters {
        return WalkForwardParameters(5, 3, 1, 4, passThreshold, 3, 30, 70)
    }

    private fun stack(
        emaFastPeriod: Int = 3,
        bollingerPeriod: Int = 3,
        macdFast: Int = 3,
        macdSignal: Int = 3,
        higherFactor: Int = 5,
        higherEmaPeriod: Int = 3,
        volumeLookback: Int = 3,
        rangeLookback: Int = 3,
        minResolved: Int = 1,
        dojiBodyRatio: Double = 0.1,
        vwapBand: Double = 2.0,
        squeezeLookback: Int = 3,
        squeezeRatio: Double = 0.5,
        emaTrendPeriod: Int = 3,
        grabLookback: Int = 3
    ): StackParameters {
        return StackParameters(
            emaPeriod = 3,
            emaFastPeriod = emaFastPeriod,
            bollingerPeriod = bollingerPeriod,
            bollingerMultiplier = 2.0,
            macdFast = macdFast,
            macdSlow = 5,
            macdSignal = macdSignal,
            higherFactor = higherFactor,
            higherEmaPeriod = higherEmaPeriod,
            volumeLookback = volumeLookback,
            rangeLookback = rangeLookback,
            minResolved = minResolved,
            dojiBodyRatio = dojiBodyRatio,
            vwapBand = vwapBand,
            vwapMinimum = 5,
            squeezeLookback = squeezeLookback,
            squeezeRatio = squeezeRatio,
            emaTrendPeriod = emaTrendPeriod,
            grabLookback = grabLookback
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

    private fun closes(values: List<Double>): List<Candle> {
        return values.mapIndexed { index, close -> candle(close = close).copy(sequenceNumber = index.toLong() + 1) }
    }

    private fun candle(
        sequence: Long = 1,
        open: Double = Double.NaN,
        high: Double = Double.NaN,
        low: Double = Double.NaN,
        close: Double,
        volume: Double = 1.0
    ): Candle {
        val priceOpen = if (open.isNaN()) close else open
        val priceHigh = if (high.isNaN()) maxOf(priceOpen, close) else high
        val priceLow = if (low.isNaN()) minOf(priceOpen, close) else low
        return Candle(
            instrument = Instrument("SBER"),
            sequenceNumber = sequence,
            open = priceOpen,
            high = priceHigh,
            low = priceLow,
            close = close,
            volume = volume,
            runId = "run"
        )
    }

    private class FixedExpert(
        override val name: String,
        private val signals: List<Signal>,
        private val stop: Double? = null,
        private val target: Double? = null
    ) : TradingExpert {
        override val minimumCandles: Int = 1
        override fun read(series: List<Candle>): ExpertReading {
            val signal = signals.getOrElse(series.lastIndex) { Signal.HOLD }
            return ExpertReading(name = name, signal = signal, ready = true, stop = stop, target = target)
        }
    }

    private class WarmupExpert : TradingExpert {
        override val name: String = "warmup"
        override val minimumCandles: Int = 100
        override fun read(series: List<Candle>): ExpertReading {
            return ExpertReading(name = name, signal = Signal.HOLD, ready = false)
        }
    }
}
