package ru.omsu.quietwater.domain.expert

import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.signal.Signal

/**
 * Ложный пробой экстремума за grab-lookback свечей: тень за уровнем и закрытие обратно.
 * Импульсный выход из диапазона считает отдельная модель, чтобы два разных входа не делили одну оценку.
 * Стоп стоит за тенью входа, тейк — у противоположного экстремума окна.
 */
class LiquidityExpert(private val parameters: StackParameters) : TradingExpert {

    override val name: String = NAME
    override val minimumCandles: Int = parameters.grabLookback + 1

    override fun read(series: List<Candle>): ExpertReading {
        if (series.size < minimumCandles) {
            return ExpertReading(name = name, signal = Signal.HOLD, ready = false)
        }
        val grab = series.dropLast(1).takeLast(parameters.grabLookback)
        val grabHigh = grab.maxOf { it.high }
        val grabLow = grab.minOf { it.low }
        val current = series.last()
        val sweptBuy = current.low < grabLow && current.close > grabLow && current.close >= current.open
        val sweptSell = current.high > grabHigh && current.close < grabHigh && current.close <= current.open
        return when {
            sweptBuy -> level(Signal.BUY, stop = current.low, target = grabHigh)
            sweptSell -> level(Signal.SELL, stop = current.high, target = grabLow)
            else -> ExpertReading(name = name, signal = Signal.HOLD, ready = true)
        }
    }

    private fun level(signal: Signal, stop: Double, target: Double): ExpertReading {
        val ordered = if (signal == Signal.BUY) stop < target else target < stop
        if (!ordered || stop == target) {
            return ExpertReading(name = name, signal = Signal.HOLD, ready = true)
        }
        return ExpertReading(name = name, signal = signal, ready = true, stop = stop, target = target)
    }

    companion object {
        const val NAME: String = "liquidity"
    }
}
