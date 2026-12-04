package ru.omsu.quietwater.adapter.persistence

import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.candle.Instrument
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class InMemoryInstrumentWindowStoreTest {

    @Test
    fun duplicateSequenceDoesNotGrowTheWindow() {
        val store = InMemoryInstrumentWindowStore(maxCandlesPerInstrument = 8)
        val instrument = Instrument("SBER")
        val candle = Candle(
            instrument = instrument,
            sequenceNumber = 3,
            open = 1.0,
            high = 2.0,
            low = 1.0,
            close = 1.5,
            volume = 1.0,
            runId = "run"
        )

        store.append(candle)
        store.append(candle)

        assertEquals(1, store.window("run", instrument).size)
    }

    @Test
    fun windowsOfDifferentRunsStaySeparateAndWeekendCandlesRemain() {
        val store = InMemoryInstrumentWindowStore(maxCandlesPerInstrument = 4)
        val instrument = Instrument("SBER")
        store.append(candle(runId = "run-a", sequence = 1, tradingDate = "2026-04-04"))
        store.append(candle(runId = "run-b", sequence = 1, tradingDate = "2026-04-06"))
        store.append(candle(runId = "run-a", sequence = 2, tradingDate = "2026-04-06"))

        assertEquals(listOf("2026-04-04", "2026-04-06"), store.window("run-a", instrument).map { it.tradingDate })
        assertEquals(listOf("2026-04-06"), store.window("run-b", instrument).map { it.tradingDate })
    }

    @Test
    fun currentTradingDateStaysIntactWhenOlderDatesAreTrimmed() {
        val store = InMemoryInstrumentWindowStore(maxCandlesPerInstrument = 2)
        val instrument = Instrument("SBER")
        store.append(candle(runId = "run-a", sequence = 1, tradingDate = "2026-04-04"))
        store.append(candle(runId = "run-a", sequence = 1, tradingDate = "2026-04-06"))
        store.append(candle(runId = "run-a", sequence = 2, tradingDate = "2026-04-06"))
        store.append(candle(runId = "run-a", sequence = 3, tradingDate = "2026-04-06"))

        assertEquals(
            listOf("2026-04-06", "2026-04-06", "2026-04-06"),
            store.window("run-a", instrument).map { it.tradingDate }
        )
    }

    private fun candle(runId: String, sequence: Long, tradingDate: String): Candle {
        return Candle(
            instrument = Instrument("SBER"),
            sequenceNumber = sequence,
            open = 1.0,
            high = 1.0,
            low = 1.0,
            close = 1.0,
            volume = 1.0,
            runId = runId,
            tradingDate = tradingDate
        )
    }
}
