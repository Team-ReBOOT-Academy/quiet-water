package ru.omsu.quietwater.domain.expert

import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.signal.Signal
import kotlin.math.sqrt

/**
 * Цена за пределами полосы VWAP открывает сделку обратно к самой линии VWAP.
 * Полоса считается по уже закрытым свечам этой даты, без текущей.
 */
class VwapExpert(private val parameters: StackParameters) : TradingExpert {

    override val name: String = NAME
    override val minimumCandles: Int = parameters.vwapMinimum

    override fun read(series: List<Candle>): ExpertReading {
        if (series.size < minimumCandles) {
            return ExpertReading(name = name, signal = Signal.HOLD, ready = false)
        }
        val anchor = anchor(series.dropLast(1)) ?: return ExpertReading(name = name, signal = Signal.HOLD, ready = true)
        val close = series.last().close
        val lower = anchor.center - parameters.vwapBand * anchor.deviation
        val upper = anchor.center + parameters.vwapBand * anchor.deviation
        return when {
            close < lower -> level(Signal.BUY, stop = close - anchor.deviation, target = anchor.center)
            close > upper -> level(Signal.SELL, stop = close + anchor.deviation, target = anchor.center)
            else -> ExpertReading(name = name, signal = Signal.HOLD, ready = true)
        }
    }

    private fun anchor(series: List<Candle>): Anchor? {
        val weights = series.map { candle -> if (candle.volume > 0.0) candle.volume else 1.0 }
        val weightSum = weights.sum()
        if (weightSum <= 0.0) {
            return null
        }
        val typical = series.map { candle -> (candle.high + candle.low + candle.close) / 3.0 }
        val center = typical.zip(weights).sumOf { (price, weight) -> price * weight } / weightSum
        val variance = typical.zip(weights).sumOf { (price, weight) ->
            val delta = price - center
            weight * delta * delta
        } / weightSum
        val deviation = sqrt(variance)
        if (deviation == 0.0) {
            return null
        }
        return Anchor(center, deviation)
    }

    private fun level(signal: Signal, stop: Double, target: Double): ExpertReading {
        val ordered = if (signal == Signal.BUY) stop < target else target < stop
        if (!ordered) {
            return ExpertReading(name = name, signal = Signal.HOLD, ready = true)
        }
        return ExpertReading(name = name, signal = signal, ready = true, stop = stop, target = target)
    }

    private data class Anchor(val center: Double, val deviation: Double)

    companion object {
        const val NAME: String = "vwap"
    }
}
