package ru.omsu.quietwater.domain.expert

import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.signal.Signal

/**
 * На минутном потоке направление даёт EMA длинного периода, волатильность — полосы Боллинджера.
 * На пятиминутном потоке импульс и откат ищутся по EMA(короткой) и гистограмме MACD.
 */
class TrendExpert(private val parameters: StackParameters) : TradingExpert {

    override val name: String = NAME
    override val minimumCandles: Int = minOf(
        parameters.emaPeriod,
        parameters.bollingerPeriod,
        parameters.emaFastPeriod,
        parameters.macdSlow + parameters.macdSignal
    )

    override fun read(series: List<Candle>): ExpertReading {
        if (series.isEmpty()) {
            return idle()
        }
        return if (isFiveMinute(series.last().timeframe)) macdRead(series) else bollingerRead(series)
    }

    private fun bollingerRead(series: List<Candle>): ExpertReading {
        val closes = series.map { it.close }
        if (closes.size < parameters.emaPeriod || closes.size < parameters.bollingerPeriod + 1) {
            return idle()
        }
        val averages = IndicatorMath.ema(closes, parameters.emaPeriod)
        val currentAverage = averages.last() ?: return idle()
        val previousAverage = averages[averages.lastIndex - 1] ?: return idle()
        val band = IndicatorMath.bollinger(closes, parameters.bollingerPeriod, parameters.bollingerMultiplier) ?: return idle()
        val close = closes.last()
        val previousClose = closes[closes.lastIndex - 1]
        val signal = when {
            currentAverage > previousAverage && previousClose <= band.middle && close > band.middle && close <= band.upper -> Signal.BUY
            currentAverage < previousAverage && previousClose >= band.middle && close < band.middle && close >= band.lower -> Signal.SELL
            else -> Signal.HOLD
        }
        return ExpertReading(name = name, signal = signal, ready = true, bias = direction(currentAverage, previousAverage))
    }

    private fun macdRead(series: List<Candle>): ExpertReading {
        val closes = series.map { it.close }
        if (closes.size < parameters.emaFastPeriod + 1) {
            return idle()
        }
        val averages = IndicatorMath.ema(closes, parameters.emaFastPeriod)
        val average = averages.last() ?: return idle()
        val histograms = IndicatorMath.histogram(closes, parameters.macdFast, parameters.macdSlow, parameters.macdSignal)
            ?: return idle()
        val histogram = histograms.first
        val previousHistogram = histograms.second
        val close = closes.last()
        val previousClose = closes[closes.lastIndex - 1]
        val signal = when {
            previousHistogram <= 0.0 && histogram > 0.0 && close > average -> Signal.BUY
            previousHistogram >= 0.0 && histogram < 0.0 && close < average -> Signal.SELL
            histogram > 0.0 && previousClose <= average && close > average -> Signal.BUY
            histogram < 0.0 && previousClose >= average && close < average -> Signal.SELL
            else -> Signal.HOLD
        }
        val bias = when {
            histogram > 0.0 -> Signal.BUY
            histogram < 0.0 -> Signal.SELL
            else -> Signal.HOLD
        }
        return ExpertReading(name = name, signal = signal, ready = true, bias = bias)
    }

    private fun idle(): ExpertReading {
        return ExpertReading(name = name, signal = Signal.HOLD, ready = false)
    }

    private fun direction(current: Double, previous: Double): Signal {
        return when {
            current > previous -> Signal.BUY
            current < previous -> Signal.SELL
            else -> Signal.HOLD
        }
    }

    private fun isFiveMinute(timeframe: String?): Boolean {
        val value = timeframe?.trim()?.lowercase().orEmpty()
        return value == "5m" || value == "5min" || value == "m5"
    }

    companion object {
        const val NAME: String = "trend"
    }
}
