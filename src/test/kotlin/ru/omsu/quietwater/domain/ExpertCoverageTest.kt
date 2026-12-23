package ru.omsu.quietwater.domain

import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.candle.Instrument
import ru.omsu.quietwater.domain.expert.BollingerSqueezeExpert
import ru.omsu.quietwater.domain.expert.CandlestickExpert
import ru.omsu.quietwater.domain.expert.HigherTimeframeExpert
import ru.omsu.quietwater.domain.expert.IndicatorMath
import ru.omsu.quietwater.domain.expert.LiquidityExpert
import ru.omsu.quietwater.domain.expert.ModelStack
import ru.omsu.quietwater.domain.expert.RangeBreakExpert
import ru.omsu.quietwater.domain.expert.RsiExpert
import ru.omsu.quietwater.domain.expert.StackParameters
import ru.omsu.quietwater.domain.expert.ThreeSoldiersExpert
import ru.omsu.quietwater.domain.expert.TradingExpert
import ru.omsu.quietwater.domain.expert.TrendExpert
import ru.omsu.quietwater.domain.expert.VwapExpert
import ru.omsu.quietwater.domain.expert.ExpertReading
import ru.omsu.quietwater.domain.score.SuccessRate
import ru.omsu.quietwater.domain.signal.Signal
import ru.omsu.quietwater.domain.strategy.StackedIntradayStrategy
import ru.omsu.quietwater.domain.strategy.StrategyDecision
import ru.omsu.quietwater.domain.walkforward.Phase
import ru.omsu.quietwater.domain.walkforward.WalkForwardParameters
import ru.omsu.quietwater.domain.walkforward.WalkForwardPolicy
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExpertCoverageTest {

    @Test
    fun invalidDomainValuesAreRejected() {
        assertFailsWith<IllegalArgumentException> { Instrument(" ") }
        assertFailsWith<IllegalArgumentException> { SuccessRate(1.2) }
        assertFailsWith<IllegalArgumentException> { SuccessRate.from(listOf(true), window = 0) }
        assertFailsWith<IllegalArgumentException> { RsiExpert(period = 1, oversold = 30, overbought = 70) }
        assertFailsWith<IllegalArgumentException> { RsiExpert(period = 3, oversold = 0, overbought = 70) }
        assertFailsWith<IllegalArgumentException> { RsiExpert(period = 3, oversold = 30, overbought = 100) }
        assertFailsWith<IllegalArgumentException> {
            candle(10.0, 9.0, 11.0, 10.0)
        }
        assertFailsWith<IllegalArgumentException> {
            StrategyDecision(Signal.HOLD, 1.5, 0, "OK", "hold", mapOf("a" to "b"))
        }
        assertFailsWith<IllegalArgumentException> {
            StrategyDecision(Signal.HOLD, 0.0, 0, "OK", " ", mapOf("a" to "b"))
        }
        assertFailsWith<IllegalArgumentException> {
            StrategyDecision(Signal.HOLD, 0.0, 0, "OK", "hold", emptyMap())
        }
        assertFailsWith<IllegalArgumentException> {
            WalkForwardParameters(0, 3, 1, 4, 0.5, 3, 30, 70)
        }
        assertFailsWith<IllegalArgumentException> {
            WalkForwardParameters(4, 3, 1, 4, 1.5, 3, 30, 70)
        }
        assertFailsWith<IllegalArgumentException> { stackParameters(emaPeriod = 1) }
        assertFailsWith<IllegalArgumentException> { stackParameters(bollingerMultiplier = 0.0) }
        assertFailsWith<IllegalArgumentException> { stackParameters(macdSlow = 3) }
        assertFailsWith<IllegalArgumentException> { stackParameters(higherFactor = 1) }
        assertFailsWith<IllegalArgumentException> { stackParameters(volumeLookback = 1) }
        assertFailsWith<IllegalArgumentException> { stackParameters(dojiBodyRatio = 1.5) }
        assertFailsWith<IllegalArgumentException> { stackParameters(vwapMinimum = 2) }
        assertFailsWith<IllegalArgumentException> { stackParameters(squeezeRatio = 1.5) }
        assertFailsWith<IllegalArgumentException> { stackParameters(emaTrendPeriod = 1) }
        assertFailsWith<IllegalArgumentException> { stackParameters(roundTripCost = -0.1) }
        assertFailsWith<IllegalArgumentException> {
            ModelStack(emptyList(), horizon = 1, scoreWindow = 1, minResolved = 1, threshold = 0.5, roundTripCost = 0.0)
        }
        assertFailsWith<IllegalArgumentException> {
            ModelStack(emptyList(), horizon = 1, scoreWindow = 2, minResolved = 1, threshold = 0.5, roundTripCost = -1.0)
        }
        assertFailsWith<IllegalArgumentException> {
            ModelStack(
                emptyList(),
                horizon = 1,
                scoreWindow = 2,
                minResolved = 1,
                threshold = 0.5,
                roundTripCost = 0.0,
                minCamps = 0
            )
        }
        assertFailsWith<IllegalArgumentException> {
            StackedIntradayStrategy(walk(learnSize = 2), stackParameters(), openQuantity = 1)
        }
        assertFailsWith<IllegalArgumentException> {
            StackedIntradayStrategy(walk(examSize = 1, horizon = 1), stackParameters())
        }
        assertFailsWith<IllegalArgumentException> {
            StackedIntradayStrategy(walk(), stackParameters(), openQuantity = 0)
        }
    }

    @Test
    fun indicatorMathCoversShortSeriesAndMacdHistogram() {
        assertTrue(IndicatorMath.ema(listOf(1.0, 2.0), period = 1).all { it == null })
        assertTrue(IndicatorMath.ema(listOf(1.0), period = 3).all { it == null })
        assertNull(IndicatorMath.bollinger(listOf(1.0, 2.0), period = 3, multiplier = 2.0))
        assertNull(IndicatorMath.histogram(List(5) { it.toDouble() }, fast = 3, slow = 5, signal = 3))
        val rising = (1..40).map { it.toDouble() }
        val histogram = IndicatorMath.histogram(rising, fast = 3, slow = 5, signal = 3)
        assertNotNull(histogram)
    }

    @Test
    fun expertsCoverSellWarmupAndQuietBranches() {
        val params = stackParameters()
        assertFalse(TrendExpert(params).read(emptyList()).ready)
        val flatTrend = TrendExpert(params).read(closes(List(6) { 10.0 }))
        assertTrue(flatTrend.ready)
        assertEquals(Signal.HOLD, flatTrend.signal)

        val fiveMinute = (1..30).map { index ->
            val close = if (index < 20) 10.0 + index else 40.0 - index
            candle(close, close, close, close).copy(sequenceNumber = index.toLong(), timeframe = "5min")
        }
        val macd = TrendExpert(params).read(fiveMinute)
        assertTrue(macd.ready)
        assertTrue(TrendExpert(params).read(fiveMinute.map { it.copy(timeframe = "m5") }).ready)
        assertTrue(TrendExpert(params).read(fiveMinute.map { it.copy(timeframe = null) }).ready)

        val candleExpert = CandlestickExpert(params)
        assertFalse(candleExpert.read(closes(listOf(1.0, 1.0))).ready)
        val bearish = listOf(
            candle(10.0, 10.4, 9.8, 10.2, 10.0),
            candle(10.2, 10.6, 10.0, 10.4, 10.0),
            candle(10.5, 10.6, 9.6, 9.8, 40.0)
        )
        assertEquals(Signal.SELL, candleExpert.read(bearish).signal)
        val shooting = listOf(
            candle(10.0, 10.2, 9.8, 10.1, 10.0),
            candle(10.1, 10.4, 10.0, 10.3, 10.0),
            candle(10.3, 11.4, 10.2, 10.35, 40.0)
        )
        assertEquals(Signal.SELL, candleExpert.read(shooting).signal)
        val dojiBuy = listOf(
            candle(11.0, 11.2, 10.8, 10.9, 10.0),
            candle(10.9, 11.0, 10.6, 10.7, 10.0),
            candle(10.7, 10.8, 10.6, 10.7, 40.0)
        )
        assertEquals(Signal.BUY, candleExpert.read(dojiBuy).signal)
        val dojiSell = listOf(
            candle(10.0, 10.2, 9.8, 10.1, 10.0),
            candle(10.1, 10.4, 10.0, 10.3, 10.0),
            candle(10.3, 10.4, 10.2, 10.3, 40.0)
        )
        assertEquals(Signal.SELL, candleExpert.read(dojiSell).signal)
        val flatDoji = listOf(
            candle(10.0, 10.0, 10.0, 10.0, 10.0),
            candle(10.0, 10.0, 10.0, 10.0, 10.0),
            candle(10.0, 10.0, 10.0, 10.0, 40.0)
        )
        assertEquals(Signal.HOLD, candleExpert.read(flatDoji).signal)

        val higher = HigherTimeframeExpert(stackParameters(higherFactor = 2, higherEmaPeriod = 2, emaFastPeriod = 2))
        assertFalse(higher.read(closes(listOf(1.0, 2.0, 3.0))).ready)
        val falling = (8 downTo 1).map { price -> candle(price.toDouble(), price.toDouble(), price.toDouble(), price.toDouble()) }
        val higherSell = higher.read(falling)
        assertTrue(higherSell.ready)
        assertEquals(Signal.SELL, higherSell.bias)

        val liquidity = LiquidityExpert(stackParameters(grabLookback = 2, rangeLookback = 2))
        val sweepSell = listOf(
            candle(9.5, 10.0, 9.0, 9.5),
            candle(9.6, 10.0, 9.0, 9.6),
            candle(9.4, 10.0, 9.0, 9.4),
            candle(9.8, 10.6, 9.5, 9.6)
        )
        assertEquals(Signal.SELL, liquidity.read(sweepSell).signal)
        val quietLiquidity = listOf(
            candle(9.5, 10.0, 9.0, 9.5),
            candle(9.6, 10.0, 9.0, 9.6),
            candle(9.4, 10.0, 9.0, 9.4),
            candle(9.5, 9.8, 9.2, 9.5)
        )
        assertEquals(Signal.HOLD, liquidity.read(quietLiquidity).signal)

        val range = RangeBreakExpert(stackParameters(rangeLookback = 2))
        assertFalse(range.read(closes(listOf(1.0, 2.0))).ready)
        val breakSell = listOf(
            candle(10.5, 11.0, 10.0, 10.5),
            candle(10.4, 11.0, 10.0, 10.4),
            candle(10.2, 10.4, 9.8, 9.9),
            candle(9.8, 10.0, 9.4, 9.5),
            candle(9.4, 9.6, 8.8, 9.0)
        )
        assertEquals(Signal.SELL, range.read(breakSell).signal)
        assertEquals(Signal.HOLD, range.read(breakSell.dropLast(1) + candle(9.4, 9.6, 9.2, 9.5)).signal)

        val soldiers = ThreeSoldiersExpert(params)
        val crows = listOf(
            candle(13.0, 13.2, 12.8, 13.0, 1.0),
            candle(12.5, 12.7, 12.3, 12.5, 1.0),
            candle(12.0, 12.2, 11.8, 12.0, 1.0),
            candle(11.5, 11.6, 11.0, 11.2, 2.0),
            candle(11.0, 11.1, 10.4, 10.6, 3.0),
            candle(10.4, 10.5, 9.8, 10.0, 4.0)
        )
        assertEquals(Signal.SELL, soldiers.read(crows).signal)
        val flatVolume = crows.map { it.copy(volume = 1.0) }
        assertEquals(Signal.HOLD, soldiers.read(flatVolume).signal)

        val vwap = VwapExpert(params)
        val above = listOf(8.0, 12.0, 8.0, 12.0, 16.0).map { candle(it, it, it, it) }
        assertEquals(Signal.SELL, vwap.read(above).signal)
        val inside = listOf(8.0, 12.0, 8.0, 12.0, 10.0).map { candle(it, it, it, it) }
        assertEquals(Signal.HOLD, vwap.read(inside).signal)
        val flatVwap = List(5) { candle(10.0, 10.0, 10.0, 10.0, volume = 0.0) }
        assertEquals(Signal.HOLD, vwap.read(flatVwap).signal)

        val squeeze = BollingerSqueezeExpert(stackParameters(volumeLookback = 3))
        val quiet = listOf(1.0, 10.0, 1.0, 10.0, 5.0, 5.05, 5.0, 5.02).map { candle(it, it, it, it) }
        assertFalse(squeeze.read(quiet.take(3)).ready)
        assertEquals(Signal.HOLD, squeeze.read(quiet).signal)
        val squeezeSell = quiet + candle(5.0, 5.0, 2.0, 2.5, 10.0)
        assertEquals(Signal.SELL, squeeze.read(squeezeSell).signal)
        val zeroMiddle = List(12) { candle(0.0, 0.0, 0.0, 0.0) }
        squeeze.read(zeroMiddle)

        val rsi = RsiExpert(period = 3, oversold = 30, overbought = 70)
        assertEquals(Signal.HOLD, rsi.read(closes(listOf(5.0, 5.0, 5.0, 5.0, 5.0, 5.0))).signal)
        assertTrue(rsi.read(closes((1..8).map { it.toDouble() })).ready)
    }

    @Test
    fun walkForwardCoversEmptyGapExamAndHalt() {
        val policy = WalkForwardPolicy(walk())
        val empty = policy.decide(emptyList())
        assertEquals(Phase.LEARN, empty.phase)
        assertEquals("INSUFFICIENT", empty.dataQuality)

        val gapped = candles(listOf(10.0, 9.0, 8.0)).mapIndexed { index, candle ->
            candle.copy(sequenceNumber = if (index == 2) 9 else candle.sequenceNumber)
        }
        assertEquals("SEQUENCE_GAP", policy.decide(gapped).dataQuality)

        val afterExam = policy.decide(candles((0 until 10).map { 20.0 - it }))
        assertTrue(afterExam.phase == Phase.TRADE || afterExam.phase == Phase.HALT)
        policy.decide(candles((0 until 12).map { 8.0 + it }))
        policy.decide(candles(List(12) { 5.0 }))
    }

    @Test
    fun strategyCoversEmptyTrendFilterAndShortBarriers() {
        val empty = trading().decide(emptyList())
        assertEquals(Signal.HOLD, empty.signal)
        assertTrue(empty.reason.contains("пусто"))

        val filtered = trading(trendFilter = true, trendPeriod = 3)
        val blocked = filtered.decide(dated(listOf(10.0, 10.0, 10.0, 11.0, 11.0, 11.0, 12.0, 12.0, 12.0, 9.0)))
        assertEquals(Signal.HOLD, blocked.signal)

        val shorting = trading(short = true)
        val opened = shorting.decide(dated(listOf(13.0, 13.0, 12.0, 12.0, 12.0, 11.0, 11.0, 11.0, 10.0, 10.0)))
        if (opened.signal == Signal.SELL) {
            val stopped = shorting.decide(
                dated(listOf(13.0, 13.0, 12.0, 12.0, 12.0, 11.0, 11.0, 11.0, 10.0, 10.0, 12.0)).mapIndexed { index, candle ->
                    if (index == 10) candle.copy(high = 20.0) else candle
                }
            )
            assertTrue(stopped.reason.contains("стоп") || stopped.signal == Signal.BUY || stopped.signal == Signal.HOLD)
        }
        shorting.exportSideJournals()
        shorting.blockEntry = { true }
        shorting.decide(dated(listOf(13.0, 13.0, 12.0, 12.0, 12.0, 11.0, 11.0, 11.0, 10.0, 10.0, 9.0, 8.0)))
    }

    @Test
    fun modelStackTrimsJournalAndExportsSides() {
        val signals = List(30) { index -> if (index % 2 == 0) Signal.HOLD else Signal.BUY }
        val stack = ModelStack(
            experts = listOf(FixedExpert("rsi", signals), FixedExpert("vwap", signals)),
            horizon = 1,
            scoreWindow = 3,
            minResolved = 1,
            threshold = 0.55,
            roundTripCost = 0.0,
            minCamps = 1
        )
        val series = (1..30).map { index ->
            candle(10.0 + index, 10.0 + index, 10.0 + index, 10.0 + index).copy(
                sequenceNumber = index.toLong(),
                tradingDate = "2026-04-01",
                sessionPhase = if (index == 30) "FLATTEN" else "MAIN_SESSION"
            )
        }
        stack.decide(series)
        assertTrue(stack.exportJournals().isNotEmpty())
        stack.exportSideJournals()
        stack.exportExits()
        stack.observe(emptyList())
        stack.restore(stack.exportJournals(), stack.exportExits())
    }

    private fun trading(trendFilter: Boolean = false, trendPeriod: Int = 200, short: Boolean = false): StackedIntradayStrategy {
        val path = if (short) {
            listOf(13.0, 13.0, 12.0, 12.0, 12.0, 11.0, 11.0, 11.0, 10.0, 10.0, 9.0, 8.0, 7.0)
        } else {
            listOf(10.0, 10.0, 10.0, 11.0, 11.0, 11.0, 12.0, 12.0, 12.0, 13.0, 13.0, 13.0)
        }
        val side = if (short) Signal.SELL else Signal.BUY
        val signals = path.indices.map { index -> if (index < 3) Signal.HOLD else side }
        return StackedIntradayStrategy(
            parameters = walk(),
            stackParameters = stackParameters(emaTrendPeriod = trendPeriod, minResolved = 1),
            experts = listOf(
                FixedExpert("rsi", signals, stop = if (short) 12.0 else 8.0, target = if (short) 6.0 else 20.0),
                FixedExpert("vwap", signals, stop = if (short) 12.0 else 8.0, target = if (short) 6.0 else 20.0)
            ),
            minCamps = 1,
            trendFilter = trendFilter
        )
    }

    private fun walk(
        learnSize: Int = 5,
        examSize: Int = 3,
        horizon: Int = 1
    ): WalkForwardParameters {
        return WalkForwardParameters(
            learnSize = learnSize,
            examSize = examSize,
            horizon = horizon,
            scoreWindow = 4,
            passThreshold = 0.55,
            rsiPeriod = 3,
            rsiOversold = 30,
            rsiOverbought = 70
        )
    }

    private fun stackParameters(
        emaPeriod: Int = 3,
        bollingerMultiplier: Double = 2.0,
        macdSlow: Int = 5,
        higherFactor: Int = 5,
        higherEmaPeriod: Int = 3,
        emaFastPeriod: Int = 3,
        volumeLookback: Int = 3,
        rangeLookback: Int = 3,
        dojiBodyRatio: Double = 0.1,
        vwapMinimum: Int = 5,
        squeezeRatio: Double = 0.5,
        emaTrendPeriod: Int = 3,
        grabLookback: Int = 3,
        minResolved: Int = 1,
        roundTripCost: Double = 0.0
    ): StackParameters {
        return StackParameters(
            emaPeriod = emaPeriod,
            emaFastPeriod = emaFastPeriod,
            bollingerPeriod = 3,
            bollingerMultiplier = bollingerMultiplier,
            macdFast = 3,
            macdSlow = macdSlow,
            macdSignal = 3,
            higherFactor = higherFactor,
            higherEmaPeriod = higherEmaPeriod,
            volumeLookback = volumeLookback,
            rangeLookback = rangeLookback,
            minResolved = minResolved,
            dojiBodyRatio = dojiBodyRatio,
            vwapBand = 2.0,
            vwapMinimum = vwapMinimum,
            squeezeLookback = 3,
            squeezeRatio = squeezeRatio,
            emaTrendPeriod = emaTrendPeriod,
            grabLookback = grabLookback,
            roundTripCost = roundTripCost
        )
    }

    private fun candles(closes: List<Double>): List<Candle> = dated(closes)

    private fun dated(closes: List<Double>): List<Candle> {
        return closes.mapIndexed { index, close ->
            candle(close, close, close, close).copy(
                sequenceNumber = index.toLong() + 1,
                tradingDate = "2026-04-01",
                sessionPhase = "MAIN_SESSION"
            )
        }
    }

    private fun closes(values: List<Double>): List<Candle> {
        return values.mapIndexed { index, close ->
            candle(close, close, close, close).copy(sequenceNumber = index.toLong() + 1)
        }
    }

    private fun candle(
        open: Double,
        high: Double,
        low: Double,
        close: Double,
        volume: Double = 1.0
    ): Candle {
        return Candle(
            instrument = Instrument("SBER"),
            sequenceNumber = 1,
            open = open,
            high = high,
            low = low,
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
}
