package ru.omsu.quietwater.domain.expert

import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.signal.Signal

data class ExpertReading(
    val name: String,
    val signal: Signal,
    val ready: Boolean,
    val bias: Signal = Signal.HOLD,
    val stop: Double? = null,
    val target: Double? = null
)

interface TradingExpert {
    val name: String
    val minimumCandles: Int
    fun read(series: List<Candle>): ExpertReading
}

data class StackParameters(
    val emaPeriod: Int,
    val emaFastPeriod: Int,
    val bollingerPeriod: Int,
    val bollingerMultiplier: Double,
    val macdFast: Int,
    val macdSlow: Int,
    val macdSignal: Int,
    val higherFactor: Int,
    val higherEmaPeriod: Int,
    val volumeLookback: Int,
    val rangeLookback: Int,
    val minResolved: Int,
    val dojiBodyRatio: Double,
    val vwapBand: Double,
    val vwapMinimum: Int,
    val squeezeLookback: Int,
    val squeezeRatio: Double,
    val emaTrendPeriod: Int,
    val grabLookback: Int,
    val roundTripCost: Double = 0.0
) {
    init {
        require(emaPeriod > 1 && emaFastPeriod > 1 && bollingerPeriod > 1) { "Периоды средних должны быть больше 1" }
        require(bollingerMultiplier > 0.0) { "Множитель Боллинджера должен быть положительным" }
        require(macdFast > 1 && macdSlow > macdFast && macdSignal > 1) { "Периоды MACD заданы некорректно" }
        require(higherFactor > 1 && higherEmaPeriod > 1) { "Старший интервал задан некорректно" }
        require(volumeLookback > 1 && rangeLookback > 1 && minResolved > 0) { "Окна моделей должны быть положительными" }
        require(dojiBodyRatio in 0.0..1.0) { "Доля тела доджи должна быть от 0 до 1" }
        require(vwapBand > 0.0 && vwapMinimum > 2) { "Полоса VWAP задана некорректно" }
        require(squeezeLookback > 1 && squeezeRatio in 0.0..1.0) { "Сжатие Боллинджера задано некорректно" }
        require(emaTrendPeriod > 1 && grabLookback > 1) { "Фильтр тренда и окно ликвидности должны быть больше 1" }
        require(roundTripCost >= 0.0) { "Круговая комиссия не может быть отрицательной" }
    }
}
