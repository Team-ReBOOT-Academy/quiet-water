package ru.omsu.quietwater.domain

import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.candle.Instrument
import ru.omsu.quietwater.domain.expert.BollingerSqueezeExpert
import ru.omsu.quietwater.domain.expert.CandlestickExpert
import ru.omsu.quietwater.domain.expert.HigherTimeframeExpert
import ru.omsu.quietwater.domain.expert.LiquidityExpert
import ru.omsu.quietwater.domain.expert.RangeBreakExpert
import ru.omsu.quietwater.domain.expert.ThreeSoldiersExpert
import ru.omsu.quietwater.domain.expert.VwapExpert
import ru.omsu.quietwater.domain.expert.ModelStack
import ru.omsu.quietwater.domain.expert.StackParameters
import ru.omsu.quietwater.domain.expert.TradingExpert
import ru.omsu.quietwater.domain.expert.TrendExpert
import ru.omsu.quietwater.domain.expert.ExpertReading
import ru.omsu.quietwater.domain.signal.Signal
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModelExpertsTest {

    @Test
    fun trendNeedsWarmupBeforeTheLongAverage() {
        val reading = TrendExpert(smallStack()).read(ohlc(listOf(10.0, 10.0), listOf(10.0), listOf(10.0), listOf(10.0)))

        assertFalse(reading.ready)
        assertEquals(Signal.HOLD, reading.signal)
    }

    @Test
    fun emaAndBollingerBuyAPullbackAndSellARally() {
        val expert = TrendExpert(smallStack())
        val buy = expert.read(flatThen(listOf(10.0, 10.0, 10.0, 9.0, 10.2)))
        val sell = expert.read(flatThen(listOf(10.0, 10.0, 10.0, 11.0, 9.8)))

        assertEquals(Signal.BUY, buy.signal)
        assertEquals(Signal.SELL, sell.signal)
    }

    @Test
    fun fiveMinuteTrendUsesMacdAndStaysQuietWithoutHistory() {
        val reading = TrendExpert(smallStack()).read(
            flatThen(listOf(10.0, 11.0, 12.0)).map { it.copy(timeframe = "5m") }
        )

        assertFalse(reading.ready)
        assertEquals(Signal.HOLD, reading.signal)
    }

    @Test
    fun hammerWithVolumeConfirmationBuysAndBareDojiHolds() {
        val expert = CandlestickExpert(smallStack(volumeLookback = 2))
        val hammer = listOf(
            candle(12.0, 12.0, 10.5, 11.0, 10.0),
            candle(11.0, 11.2, 9.5, 10.0, 10.0),
            candle(10.0, 10.3, 8.0, 10.2, 50.0)
        )
        val doji = listOf(
            candle(12.0, 12.2, 11.5, 11.6, 10.0),
            candle(11.6, 11.6, 10.4, 10.5, 10.0),
            candle(10.5, 10.7, 10.3, 10.5, 10.0)
        )

        assertEquals(Signal.BUY, expert.read(hammer).signal)
        assertEquals(Signal.HOLD, expert.read(doji).signal)
    }

    @Test
    fun bullishEngulfingBuys() {
        val expert = CandlestickExpert(smallStack(volumeLookback = 2))
        val series = listOf(
            candle(11.0, 11.2, 10.4, 10.6, 10.0),
            candle(10.0, 10.2, 8.8, 9.0, 10.0),
            candle(8.7, 10.4, 8.6, 10.3, 40.0)
        )

        assertEquals(Signal.BUY, expert.read(series).signal)
    }

    @Test
    fun liquiditySweepBuysWithStopAndTarget() {
        val expert = LiquidityExpert(smallStack(rangeLookback = 2))
        val series = listOf(
            candle(9.5, 10.0, 9.0, 9.5, 1.0),
            candle(9.6, 10.0, 9.0, 9.6, 1.0),
            candle(9.4, 10.0, 9.0, 9.4, 1.0),
            candle(9.5, 10.0, 9.0, 9.5, 1.0),
            candle(9.0, 9.3, 8.5, 9.2, 1.0)
        )
        val reading = expert.read(series)

        assertEquals(Signal.BUY, reading.signal)
        assertEquals(8.5, reading.stop)
        assertEquals(10.0, reading.target)
    }

    @Test
    fun threeRisingCandlesBreakTheRange() {
        val expert = RangeBreakExpert(smallStack(rangeLookback = 2))
        val series = listOf(
            candle(9.5, 10.0, 9.0, 9.5, 1.0),
            candle(9.6, 10.0, 9.0, 9.6, 1.0),
            candle(10.1, 10.3, 10.0, 10.2, 1.0),
            candle(10.2, 10.6, 10.1, 10.5, 1.0),
            candle(10.5, 11.0, 10.4, 10.8, 1.0)
        )

        assertEquals(Signal.BUY, expert.read(series).signal)
    }

    @Test
    fun liquidityWarmupHolds() {
        val reading = LiquidityExpert(smallStack(rangeLookback = 5)).read(listOf(candle(1.0, 1.0, 1.0, 1.0, 1.0)))

        assertFalse(reading.ready)
        assertEquals(Signal.HOLD, reading.signal)
    }

    @Test
    fun higherTimeframeBiasFollowsTheAggregatedRise() {
        val expert = HigherTimeframeExpert(smallStack(higherFactor = 2, higherEmaPeriod = 2, emaFastPeriod = 2))
        val rising = (1..8).map { price -> candle(price.toDouble(), price.toDouble(), price.toDouble(), price.toDouble(), 1.0) }
        val reading = expert.read(rising)

        assertTrue(reading.ready)
        assertEquals(Signal.BUY, reading.bias)
    }

    @Test
    fun vwapBuysBelowTwoDeviationsAndAimsAtTheLine() {
        val reading = VwapExpert(smallStack()).read(
            listOf(8.0, 12.0, 8.0, 12.0, 4.0).map { candle(it, it, it, it, 1.0) }
        )

        assertEquals(Signal.BUY, reading.signal)
        assertEquals(10.0, reading.target)
        assertTrue((reading.stop ?: 0.0) < 4.0)
    }

    @Test
    fun threeSoldiersBuyOnlyAboveTheTrendAverage() {
        val expert = ThreeSoldiersExpert(smallStack())
        val series = listOf(
            candle(9.5, 10.0, 9.5, 10.0, 1.0),
            candle(9.5, 10.0, 9.5, 10.0, 1.0),
            candle(9.5, 10.0, 9.5, 10.0, 1.0),
            candle(10.5, 11.0, 10.5, 11.0, 2.0),
            candle(11.5, 12.0, 11.5, 12.0, 3.0),
            candle(12.5, 13.0, 12.5, 13.0, 4.0)
        )

        assertEquals(Signal.BUY, expert.read(series).signal)
        assertEquals(Signal.HOLD, expert.read(series.take(3)).signal)
    }

    @Test
    fun squeezeBreakoutNeedsAVolatilityDipAndAVolumeSpike() {
        val expert = BollingerSqueezeExpert(smallStack(volumeLookback = 3))
        val quiet = listOf(1.0, 10.0, 1.0, 10.0, 5.0, 5.05, 5.0, 5.02).map { candle(it, it, it, it, 1.0) }
        val withoutVolume = quiet + candle(5.0, 8.0, 5.0, 7.5, 1.0)
        val withVolume = quiet + candle(5.0, 8.0, 5.0, 7.5, 10.0)

        assertEquals(Signal.HOLD, expert.read(withoutVolume).signal)
        assertEquals(Signal.BUY, expert.read(withVolume).signal)
    }

    @Test
    fun oneRuleDoesNotGiveTheCampASide() {
        val vote = stack(
            ScriptedExpert("rsi", List(5) { Signal.BUY }),
            ScriptedExpert("vwap", List(5) { Signal.HOLD })
        ).decide(rising(5))

        assertEquals(Signal.HOLD, vote.signal)
        assertEquals("HOLD:0.00", vote.votes["camp-reversion"])
        assertTrue(vote.reason.contains("двух согласных"))
    }

    @Test
    fun twoAdmittedCampsOpenAndOneCampStaysHold() {
        val both = stack(
            ScriptedExpert("rsi", longs),
            ScriptedExpert("vwap", longs),
            ScriptedExpert("trend", longs),
            ScriptedExpert("three-soldiers", longs)
        ).decide(rising(longs.size))
        val alone = stack(
            ScriptedExpert("rsi", longs),
            ScriptedExpert("vwap", longs)
        ).decide(rising(longs.size))

        assertEquals(Signal.BUY, both.signal)
        assertEquals(1.0, both.confidence)
        assertEquals(Signal.HOLD, alone.signal)
        assertEquals("BUY:1.00", alone.votes["camp-reversion"])
        assertTrue(alone.reason.contains("одного допущенного"))
    }

    @Test
    fun oppositeAdmittedCampsCancel() {
        val vote = stack(
            ScriptedExpert("rsi", splitLongs),
            ScriptedExpert("vwap", splitLongs),
            ScriptedExpert("trend", splitShorts),
            ScriptedExpert("three-soldiers", splitShorts)
        ).decide(splitPath())

        assertEquals(Signal.HOLD, vote.signal)
        assertTrue(vote.reason.contains("перевеса"))
        assertEquals("BUY:1.00", vote.votes["camp-reversion"])
        assertEquals("SELL:1.00", vote.votes["camp-continuation"])
    }

    @Test
    fun wickThroughTheStopIsScoredAtTheClose() {
        val signals = listOf(Signal.HOLD, Signal.BUY, Signal.HOLD, Signal.BUY, Signal.BUY)
        val candles = listOf(
            candle(10.0, 10.0, 10.0, 10.0, 1.0),
            candle(10.0, 10.0, 10.0, 10.0, 1.0),
            candle(12.0, 12.0, 8.0, 12.0, 1.0),
            candle(10.0, 10.0, 10.0, 10.0, 1.0),
            candle(11.0, 11.0, 8.0, 11.0, 1.0)
        ).mapIndexed { index, item -> item.copy(sequenceNumber = index.toLong() + 1) }
        val vote = stack(
            ScriptedExpert("rsi", signals, stop = 9.0, target = 30.0),
            ScriptedExpert("vwap", signals, stop = 9.0, target = 30.0),
            horizon = 10
        ).decide(candles)

        assertEquals(Signal.HOLD, vote.signal)
        assertEquals("BUY:1.00", vote.votes["camp-reversion"])
        assertTrue(vote.reason.contains("одного допущенного"))
    }

    @Test
    fun roundTripCostTurnsPennyGainsIntoLosses() {
        val signals = listOf(Signal.HOLD, Signal.BUY, Signal.HOLD, Signal.BUY, Signal.BUY)
        val vote = stack(
            ScriptedExpert("rsi", signals),
            ScriptedExpert("vwap", signals),
            roundTripCost = 0.001
        ).decide(listOf(100.0, 100.0, 100.05, 100.05, 100.10).let { risingPrices ->
            risingPrices.mapIndexed { index, close ->
                candle(close, close, close, close, 1.0).copy(sequenceNumber = index.toLong() + 1)
            }
        })

        assertEquals(Signal.HOLD, vote.signal)
        assertEquals("BUY:0.00", vote.votes["camp-reversion"])
        assertTrue(vote.reason.contains("правильность"))
    }

    @Test
    fun theLargestWinDoesNotOpenAdmission() {
        val signals = listOf(Signal.HOLD, Signal.BUY, Signal.HOLD, Signal.BUY, Signal.BUY)
        val closes = listOf(10.0, 10.0, 20.0, 20.0, 19.0)
        val vote = stack(
            ScriptedExpert("rsi", signals),
            ScriptedExpert("vwap", signals)
        ).decide(closes.mapIndexed { index, close ->
            candle(close, close, close, close, 1.0).copy(sequenceNumber = index.toLong() + 1)
        })

        assertEquals(Signal.HOLD, vote.signal)
        assertEquals("BUY:0.00", vote.votes["camp-reversion"])
        assertTrue(vote.reason.contains("правильность"))
    }

    @Test
    fun journalKeepsEarlierDatesForTheSameInstrument() {
        val signals = listOf(Signal.HOLD, Signal.BUY, Signal.BUY)
        val model = stack(
            ScriptedExpert("rsi", signals),
            ScriptedExpert("vwap", signals),
            minResolved = 2
        )
        model.decide(dated(listOf(10.0, 10.0, 12.0), "2026-04-01"))
        val vote = model.decide(dated(listOf(10.0, 10.0, 12.0), "2026-04-02"))

        assertEquals("BUY:1.00", vote.votes["camp-reversion"])
        assertTrue(vote.reason.contains("одного допущенного"))
    }

    @Test
    fun campStaysSilentUntilEnoughExits() {
        val vote = stack(
            ScriptedExpert("rsi", longs),
            ScriptedExpert("vwap", longs),
            minResolved = 12
        ).decide(rising(longs.size))

        assertEquals(Signal.HOLD, vote.signal)
        assertTrue(vote.reason.contains("правильность"))
    }

    private fun smallStack(
        volumeLookback: Int = 20,
        rangeLookback: Int = 20,
        higherFactor: Int = 5,
        higherEmaPeriod: Int = 3,
        emaFastPeriod: Int = 3
    ): StackParameters {
        return StackParameters(
            emaPeriod = 3,
            emaFastPeriod = emaFastPeriod,
            bollingerPeriod = 3,
            bollingerMultiplier = 2.0,
            macdFast = 3,
            macdSlow = 5,
            macdSignal = 3,
            higherFactor = higherFactor,
            higherEmaPeriod = higherEmaPeriod,
            volumeLookback = volumeLookback,
            rangeLookback = rangeLookback,
            minResolved = 1,
            dojiBodyRatio = 0.1,
            vwapBand = 2.0,
            vwapMinimum = 5,
            squeezeLookback = 3,
            squeezeRatio = 0.5,
            emaTrendPeriod = 3,
            grabLookback = rangeLookback
        )
    }

    private val longs = listOf(Signal.HOLD, Signal.BUY, Signal.HOLD, Signal.BUY, Signal.BUY)

    private val splitLongs = listOf(
        Signal.HOLD, Signal.BUY, Signal.HOLD, Signal.HOLD, Signal.HOLD, Signal.BUY, Signal.HOLD, Signal.HOLD, Signal.BUY
    )

    private val splitShorts = listOf(
        Signal.HOLD, Signal.HOLD, Signal.HOLD, Signal.SELL, Signal.HOLD, Signal.HOLD, Signal.HOLD, Signal.SELL, Signal.SELL
    )

    private fun rising(size: Int): List<Candle> {
        return listOf(10.0, 10.0, 12.0, 12.0, 14.0).take(size).mapIndexed { index, close ->
            candle(close, close, close, close, 1.0).copy(sequenceNumber = index.toLong() + 1)
        }
    }

    private fun splitPath(): List<Candle> {
        return listOf(10.0, 10.0, 12.0, 12.0, 10.0, 10.0, 12.0, 14.0, 12.0).mapIndexed { index, close ->
            candle(close, close, close, close, 1.0).copy(sequenceNumber = index.toLong() + 1)
        }
    }

    private fun dated(closes: List<Double>, tradingDate: String): List<Candle> {
        return closes.mapIndexed { index, close ->
            candle(close, close, close, close, 1.0).copy(
                sequenceNumber = index.toLong() + 1,
                tradingDate = tradingDate
            )
        }
    }

    private fun stack(
        vararg experts: TradingExpert,
        horizon: Int = 1,
        minResolved: Int = 1,
        roundTripCost: Double = 0.0
    ): ModelStack {
        return ModelStack(
            experts = experts.toList(),
            horizon = horizon,
            scoreWindow = 20,
            minResolved = minResolved,
            threshold = 0.55,
            roundTripCost = roundTripCost
        )
    }

    private fun flatThen(closes: List<Double>): List<Candle> {
        return closes.map { candle(it, it, it, it, 1.0) }
    }

    private fun ohlc(opens: List<Double>, highs: List<Double>, lows: List<Double>, closes: List<Double>): List<Candle> {
        return closes.indices.map { index -> candle(opens[index], highs[index], lows[index], closes[index], 1.0) }
    }

    private fun candle(open: Double, high: Double, low: Double, close: Double, volume: Double): Candle {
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

    private class ScriptedExpert(
        override val name: String,
        private val signals: List<Signal>,
        private val stop: Double? = null,
        private val target: Double? = null
    ) : TradingExpert {
        override val minimumCandles: Int = 1

        override fun read(series: List<Candle>): ExpertReading {
            val signal = signals[series.lastIndex]
            return ExpertReading(name = name, signal = signal, ready = true, stop = stop, target = target)
        }
    }
}
