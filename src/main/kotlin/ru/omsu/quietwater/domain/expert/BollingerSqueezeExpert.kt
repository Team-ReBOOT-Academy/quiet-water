package ru.omsu.quietwater.domain.expert

import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.signal.Signal
import kotlin.math.abs

/**
 * Сжатие — полоса Боллинджера уже, чем её недавняя средняя ширина.
 * Вход только если следующая свеча закрылась за границей и объём выше среднего.
 */
class BollingerSqueezeExpert(private val parameters: StackParameters) : TradingExpert {

    override val name: String = NAME
    override val minimumCandles: Int = parameters.bollingerPeriod + parameters.squeezeLookback + 1

    override fun read(series: List<Candle>): ExpertReading {
        if (series.size < minimumCandles) {
            return ExpertReading(name = name, signal = Signal.HOLD, ready = false)
        }
        val closes = series.map { it.close }
        val widths = closes.indices.mapNotNull { index -> width(closes.subList(0, index + 1)) }
        if (widths.size < parameters.squeezeLookback + 1) {
            return ExpertReading(name = name, signal = Signal.HOLD, ready = false)
        }
        val previous = widths[widths.lastIndex - 1]
        val baseline = widths.dropLast(2).takeLast(parameters.squeezeLookback).average()
        if (baseline <= 0.0 || previous >= baseline * parameters.squeezeRatio) {
            return ExpertReading(name = name, signal = Signal.HOLD, ready = true)
        }
        val band = IndicatorMath.bollinger(
            closes.dropLast(1),
            parameters.bollingerPeriod,
            parameters.bollingerMultiplier
        ) ?: return ExpertReading(name = name, signal = Signal.HOLD, ready = true)
        val current = series.last()
        val averageVolume = series.dropLast(1).takeLast(parameters.volumeLookback).map { it.volume }.average()
        if (current.volume <= averageVolume) {
            return ExpertReading(name = name, signal = Signal.HOLD, ready = true)
        }
        val span = band.upper - band.lower
        return when {
            current.close > band.upper -> ExpertReading(
                name = name,
                signal = Signal.BUY,
                ready = true,
                stop = band.lower,
                target = current.close + span
            )
            current.close < band.lower -> ExpertReading(
                name = name,
                signal = Signal.SELL,
                ready = true,
                stop = band.upper,
                target = current.close - span
            )
            else -> ExpertReading(name = name, signal = Signal.HOLD, ready = true)
        }
    }

    private fun width(closes: List<Double>): Double? {
        val band = IndicatorMath.bollinger(closes, parameters.bollingerPeriod, parameters.bollingerMultiplier) ?: return null
        if (abs(band.middle) == 0.0) {
            return null
        }
        return (band.upper - band.lower) / abs(band.middle)
    }

    companion object {
        const val NAME: String = "bollinger-squeeze"
    }
}
