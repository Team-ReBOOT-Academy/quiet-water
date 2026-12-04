package ru.omsu.quietwater.adapter.persistence

import ru.omsu.quietwater.application.port.outbound.InstrumentWindowStore
import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.candle.Instrument

class InMemoryInstrumentWindowStore(
    private val maxCandlesPerInstrument: Int
) : InstrumentWindowStore {

    private val windows = mutableMapOf<String, ArrayDeque<Candle>>()

    override fun append(candle: Candle) {
        val deque = windows.getOrPut(key(candle.runId, candle.instrument)) { ArrayDeque() }
        val last = deque.lastOrNull()
        if (last != null && last.sequenceNumber == candle.sequenceNumber && last.tradingDate == candle.tradingDate) {
            return
        }
        deque.addLast(candle)
        val newestDate = deque.last().tradingDate
        while (deque.size > maxCandlesPerInstrument) {
            val oldest = deque.first()
            if (!newestDate.isNullOrBlank() && oldest.tradingDate == newestDate) {
                break
            }
            deque.removeFirst()
        }
    }

    override fun replace(runId: String, instrument: Instrument, candles: List<Candle>) {
        val mapKey = key(runId, instrument)
        if (candles.isEmpty()) {
            windows.remove(mapKey)
            return
        }
        windows[mapKey] = ArrayDeque(candles)
    }

    override fun window(runId: String, instrument: Instrument): List<Candle> {
        return windows[key(runId, instrument)]?.toList().orEmpty()
    }

    private fun key(runId: String, instrument: Instrument): String {
        return "$runId|${instrument.key}"
    }
}
