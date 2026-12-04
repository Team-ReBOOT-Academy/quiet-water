package ru.omsu.quietwater.domain.expert

import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.signal.Signal

/**
 * Импульс из трёх свечей за границу диапазона. Это пробой, не ложный пробой:
 * у него свой вес, общий с охотой за ликвидностью он больше не делится.
 * Стоп стоит за экстремумом трёх свечей, тейк — на ширину диапазона от входа.
 */
class RangeBreakExpert(private val parameters: StackParameters) : TradingExpert {

    override val name: String = NAME
    override val minimumCandles: Int = parameters.rangeLookback + 3

    override fun read(series: List<Candle>): ExpertReading {
        if (series.size < minimumCandles) {
            return ExpertReading(name = name, signal = Signal.HOLD, ready = false)
        }
        val range = series.dropLast(3).takeLast(parameters.rangeLookback)
        val rangeHigh = range.maxOf { it.high }
        val rangeLow = range.minOf { it.low }
        val last = series.takeLast(3)
        val current = last.last()
        val impulseBuy = last.zipWithNext().all { (previous, next) -> next.close > previous.close } &&
            current.close > rangeHigh
        val impulseSell = last.zipWithNext().all { (previous, next) -> next.close < previous.close } &&
            current.close < rangeLow
        return when {
            impulseBuy -> level(Signal.BUY, stop = last.minOf { it.low }, target = current.close + (rangeHigh - rangeLow))
            impulseSell -> level(Signal.SELL, stop = last.maxOf { it.high }, target = current.close - (rangeHigh - rangeLow))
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
        const val NAME: String = "range-break"
    }
}
