package ru.omsu.quietwater.domain.expert

import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.signal.Signal

/**
 * Каждые [StackParameters.higherFactor] младших свечей собираются в одну старшую.
 * Сигнал — откат младшей цены к своей EMA по направлению старшей EMA.
 * Этот голос входит в лагерь продолжения наравне с остальными и больше не выключает противоположный лагерь.
 */
class HigherTimeframeExpert(private val parameters: StackParameters) : TradingExpert {

    override val name: String = NAME
    override val minimumCandles: Int = parameters.higherFactor * (parameters.higherEmaPeriod + 1)

    override fun read(series: List<Candle>): ExpertReading {
        val higher = aggregate(series)
        if (higher.size < parameters.higherEmaPeriod + 1 || series.size < parameters.emaFastPeriod + 1) {
            return ExpertReading(name = name, signal = Signal.HOLD, ready = false)
        }
        val higherAverage = IndicatorMath.ema(higher.map { it.close }, parameters.higherEmaPeriod)
        val higherNow = higherAverage.last() ?: return ExpertReading(name = name, signal = Signal.HOLD, ready = false)
        val higherPrevious = higherAverage[higherAverage.lastIndex - 1]
            ?: return ExpertReading(name = name, signal = Signal.HOLD, ready = false)
        val bias = when {
            higherNow > higherPrevious -> Signal.BUY
            higherNow < higherPrevious -> Signal.SELL
            else -> Signal.HOLD
        }
        val lowerAverage = IndicatorMath.ema(series.map { it.close }, parameters.emaFastPeriod)
        val average = lowerAverage.last() ?: return ExpertReading(name = name, signal = Signal.HOLD, ready = true, bias = bias)
        val close = series.last().close
        val previousClose = series[series.lastIndex - 1].close
        val signal = when {
            bias == Signal.BUY && previousClose <= average && close > average -> Signal.BUY
            bias == Signal.SELL && previousClose >= average && close < average -> Signal.SELL
            else -> Signal.HOLD
        }
        return ExpertReading(name = name, signal = signal, ready = true, bias = bias)
    }

    private fun aggregate(series: List<Candle>): List<Candle> {
        if (series.size < parameters.higherFactor) {
            return emptyList()
        }
        val complete = series.size - series.size % parameters.higherFactor
        return series.take(complete).chunked(parameters.higherFactor).map { group ->
            val first = group.first()
            group.last().copy(
                open = first.open,
                high = group.maxOf { it.high },
                low = group.minOf { it.low },
                close = group.last().close,
                volume = group.sumOf { it.volume }
            )
        }
    }

    companion object {
        const val NAME: String = "higher-timeframe"
    }
}
