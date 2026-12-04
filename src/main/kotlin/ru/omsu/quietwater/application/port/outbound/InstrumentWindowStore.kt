package ru.omsu.quietwater.application.port.outbound

import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.candle.Instrument

interface InstrumentWindowStore {
    fun append(candle: Candle)
    fun replace(runId: String, instrument: Instrument, candles: List<Candle>)
    fun window(runId: String, instrument: Instrument): List<Candle>
}
