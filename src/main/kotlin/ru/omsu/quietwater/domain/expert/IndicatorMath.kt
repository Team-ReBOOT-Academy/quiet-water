package ru.omsu.quietwater.domain.expert

import kotlin.math.sqrt

internal object IndicatorMath {

    fun ema(values: List<Double>, period: Int): List<Double?> {
        if (period < 2 || values.size < period) {
            return List(values.size) { null }
        }
        val weight = 2.0 / (period + 1.0)
        val result = MutableList<Double?>(values.size) { null }
        var previous = values.take(period).average()
        result[period - 1] = previous
        for (index in period until values.size) {
            previous = values[index] * weight + previous * (1.0 - weight)
            result[index] = previous
        }
        return result
    }

    fun bollinger(values: List<Double>, period: Int, multiplier: Double): Band? {
        if (values.size < period) {
            return null
        }
        val window = values.takeLast(period)
        val middle = window.average()
        val variance = window.sumOf { value ->
            val delta = value - middle
            delta * delta
        } / period
        val deviation = sqrt(variance)
        return Band(
            middle = middle,
            upper = middle + multiplier * deviation,
            lower = middle - multiplier * deviation
        )
    }

    fun histogram(values: List<Double>, fast: Int, slow: Int, signal: Int): Pair<Double, Double>? {
        val fastLine = ema(values, fast)
        val slowLine = ema(values, slow)
        val macd = values.indices.map { index ->
            val fastValue = fastLine[index]
            val slowValue = slowLine[index]
            if (fastValue == null || slowValue == null) null else fastValue - slowValue
        }
        val compact = macd.filterNotNull()
        if (compact.size < signal + 1) {
            return null
        }
        val signalLine = ema(compact, signal)
        val current = signalLine.last() ?: return null
        val previous = signalLine[signalLine.lastIndex - 1] ?: return null
        val currentMacd = compact.last()
        val previousMacd = compact[compact.lastIndex - 1]
        return (currentMacd - current) to (previousMacd - previous)
    }
}

internal data class Band(val middle: Double, val upper: Double, val lower: Double)
