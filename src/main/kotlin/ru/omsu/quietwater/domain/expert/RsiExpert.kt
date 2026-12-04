package ru.omsu.quietwater.domain.expert

import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.signal.Signal

/**
 * Возврат по RSI Уайлдера. Сигнал строится только по переданному ряду.
 * Покупка — предыдущий RSI был ниже перепроданности и закрытие выросло.
 * Продажа — предыдущий RSI был выше перекупленности и закрытие упало.
 */
class RsiExpert(
    private val period: Int,
    private val oversold: Int,
    private val overbought: Int
) : TradingExpert {

    init {
        require(period > 1) { "Период RSI должен быть больше 1" }
        require(oversold in 1 until overbought) { "Зоны RSI заданы некорректно" }
        require(overbought < 100) { "Перекупленность должна быть ниже 100" }
    }

    override val name: String = NAME
    override val minimumCandles: Int = period + 2

    override fun read(series: List<Candle>): ExpertReading {
        val closes = series.map { candle -> candle.close }
        if (closes.size < minimumCandles) {
            return ExpertReading(name = name, signal = Signal.HOLD, ready = false)
        }
        val currentRsi = wilderRsi(closes)
        val previousRsi = wilderRsi(closes.dropLast(1))
        if (currentRsi == null || previousRsi == null) {
            return ExpertReading(name = name, signal = Signal.HOLD, ready = false)
        }
        val currentClose = closes.last()
        val previousClose = closes[closes.lastIndex - 1]
        val signal = when {
            previousRsi < oversold && currentClose > previousClose -> Signal.BUY
            previousRsi > overbought && currentClose < previousClose -> Signal.SELL
            else -> Signal.HOLD
        }
        return ExpertReading(name = name, signal = signal, ready = true)
    }

    /**
     * Первое среднее за [period] изменений, дальше сглаживание
     * (предыдущее * (period - 1) + текущее) / period. Пересчёт идёт от начала переданного ряда.
     */
    private fun wilderRsi(closes: List<Double>): Double? {
        if (closes.size < period + 1) {
            return null
        }
        val changes = closes.zipWithNext { previous, current -> current - previous }
        var averageGain = changes.take(period).sumOf { change -> if (change > 0) change else 0.0 } / period
        var averageLoss = changes.take(period).sumOf { change -> if (change < 0) -change else 0.0 } / period
        for (change in changes.drop(period)) {
            val gain = if (change > 0) change else 0.0
            val loss = if (change < 0) -change else 0.0
            averageGain = (averageGain * (period - 1) + gain) / period
            averageLoss = (averageLoss * (period - 1) + loss) / period
        }
        if (averageLoss == 0.0) {
            return if (averageGain == 0.0) 50.0 else 100.0
        }
        val relativeStrength = averageGain / averageLoss
        return 100.0 - (100.0 / (1.0 + relativeStrength))
    }

    companion object {
        const val NAME: String = "rsi"
    }
}
