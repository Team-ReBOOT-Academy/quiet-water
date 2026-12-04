package ru.omsu.quietwater.domain.expert

import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.signal.Signal
import kotlin.math.abs

/**
 * Молот, поглощение и доджи. Сигнал даётся только если объём текущей свечи выше среднего объёма предыдущих.
 * Закрытие по свою сторону от средней само по себе подтверждением не считается: оно выполняется слишком часто.
 */
class CandlestickExpert(private val parameters: StackParameters) : TradingExpert {

    override val name: String = NAME
    override val minimumCandles: Int = 3

    override fun read(series: List<Candle>): ExpertReading {
        if (series.size < minimumCandles) {
            return ExpertReading(name = name, signal = Signal.HOLD, ready = false)
        }
        val current = series.last()
        val previous = series[series.lastIndex - 1]
        val signal = when {
            bullishEngulfing(previous, current) && confirmed(series) -> Signal.BUY
            bearishEngulfing(previous, current) && confirmed(series) -> Signal.SELL
            hammer(current) && declining(series) && confirmed(series) -> Signal.BUY
            shootingStar(current) && rising(series) && confirmed(series) -> Signal.SELL
            doji(current) && declining(series) && confirmed(series) -> Signal.BUY
            doji(current) && rising(series) && confirmed(series) -> Signal.SELL
            else -> Signal.HOLD
        }
        return ExpertReading(name = name, signal = signal, ready = true)
    }

    private fun confirmed(series: List<Candle>): Boolean {
        val current = series.last()
        val history = series.dropLast(1).takeLast(parameters.volumeLookback)
        return history.isNotEmpty() && current.volume > history.map { it.volume }.average()
    }

    private fun declining(series: List<Candle>): Boolean {
        val third = series[series.lastIndex - 2].close
        val second = series[series.lastIndex - 1].close
        return third > second
    }

    private fun rising(series: List<Candle>): Boolean {
        val third = series[series.lastIndex - 2].close
        val second = series[series.lastIndex - 1].close
        return third < second
    }

    private fun bullishEngulfing(previous: Candle, current: Candle): Boolean {
        return previous.close < previous.open &&
            current.close > current.open &&
            current.open <= previous.close &&
            current.close >= previous.open
    }

    private fun bearishEngulfing(previous: Candle, current: Candle): Boolean {
        return previous.close > previous.open &&
            current.close < current.open &&
            current.open >= previous.close &&
            current.close <= previous.open
    }

    private fun hammer(candle: Candle): Boolean {
        val range = candle.high - candle.low
        if (range <= 0.0) {
            return false
        }
        val body = abs(candle.close - candle.open)
        val lower = minOf(candle.open, candle.close) - candle.low
        val upper = candle.high - maxOf(candle.open, candle.close)
        return lower >= body * 2.0 && upper <= body
    }

    private fun shootingStar(candle: Candle): Boolean {
        val range = candle.high - candle.low
        if (range <= 0.0) {
            return false
        }
        val body = abs(candle.close - candle.open)
        val upper = candle.high - maxOf(candle.open, candle.close)
        val lower = minOf(candle.open, candle.close) - candle.low
        return upper >= body * 2.0 && lower <= body
    }

    private fun doji(candle: Candle): Boolean {
        val range = candle.high - candle.low
        if (range <= 0.0) {
            return false
        }
        return abs(candle.close - candle.open) / range <= parameters.dojiBodyRatio
    }

    companion object {
        const val NAME: String = "candle-pattern"
    }
}
