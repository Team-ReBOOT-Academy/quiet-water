package ru.omsu.quietwater.domain.expert

import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.signal.Signal

/**
 * Три одноцветные свечи с растущим объёмом. Лонг только выше EMA, шорт только ниже.
 */
class ThreeSoldiersExpert(private val parameters: StackParameters) : TradingExpert {

    override val name: String = NAME
    override val minimumCandles: Int = parameters.emaTrendPeriod + 2

    override fun read(series: List<Candle>): ExpertReading {
        if (series.size < minimumCandles) {
            return ExpertReading(name = name, signal = Signal.HOLD, ready = false)
        }
        val average = IndicatorMath.ema(series.map { it.close }, parameters.emaTrendPeriod).last()
            ?: return ExpertReading(name = name, signal = Signal.HOLD, ready = false)
        val last = series.takeLast(3)
        val volumesRise = last.zipWithNext().all { (previous, next) -> next.volume > previous.volume }
        if (!volumesRise) {
            return ExpertReading(name = name, signal = Signal.HOLD, ready = true)
        }
        val close = last.last().close
        val soldiers = last.all { it.close > it.open } && close > average
        val crows = last.all { it.close < it.open } && close < average
        val signal = when {
            soldiers -> Signal.BUY
            crows -> Signal.SELL
            else -> Signal.HOLD
        }
        return ExpertReading(name = name, signal = signal, ready = true)
    }

    companion object {
        const val NAME: String = "three-soldiers"
    }
}