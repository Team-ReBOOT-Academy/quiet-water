package ru.omsu.quietwater.adapter.persistence

import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.candle.Instrument
import ru.omsu.quietwater.domain.recommendation.Recommendation
import ru.omsu.quietwater.domain.signal.Signal
import ru.omsu.quietwater.domain.strategy.StoredPosition
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InMemoryRunStateTest {

    @Test
    fun cursorNeverMovesBackwardsAndDuplicateCandleIsIgnored() {
        val state = InMemoryRunState()
        state.saveCursor("run-1", "SBER", 5)
        state.saveCursor("run-1", "SBER", 3)
        state.insertCandle(candle(sequence = 5))
        state.insertCandle(candle(sequence = 5))

        assertEquals(5L, state.lastSequence("run-1", "SBER"))
        assertEquals(1, state.candles().size)
    }

    @Test
    fun duplicateSourceEventRollsBackTheCandleAndCursor() {
        val state = InMemoryRunState()
        val recommendation = recommendation()

        assertFailsWith<IllegalStateException> {
            state.transaction { work ->
                work.insertCandle(candle(sequence = 4))
                work.saveCursor("run-1", "SBER", 4)
                work.replaceAlgorithm(
                    positions = listOf(StoredPosition("run-1", "SBER", "2026-04-01", 1, 4, 9.0, 12.0)),
                    journals = mapOf("run-1|SBER" to mapOf("reversion" to listOf(0.2))),
                    exits = mapOf("run-1|SBER" to setOf("reversion|2026-04-01|4"))
                )
                work.insertRecommendation(recommendation)
                work.insertRecommendation(recommendation)
            }
        }

        assertTrue(state.candles().isEmpty())
        assertNull(state.lastSequence("run-1", "SBER"))
        assertTrue(state.positions().isEmpty())
        assertTrue(state.journals().isEmpty())
        assertTrue(state.exits().isEmpty())
        assertNull(state.findBySource("evt-1"))
    }

    private fun candle(sequence: Long): Candle {
        return Candle(
            instrument = Instrument("SBER"),
            sequenceNumber = sequence,
            open = 10.0,
            high = 10.0,
            low = 10.0,
            close = 10.0,
            volume = 1.0,
            runId = "run-1",
            tradingDate = "2026-04-01"
        )
    }

    private fun recommendation(): Recommendation {
        return Recommendation(
            sourceEventId = "evt-1",
            correlationId = "run-1",
            instrument = Instrument("SBER"),
            runId = "run-1",
            sequenceNumber = 4,
            signal = Signal.HOLD,
            confidence = 0.0,
            suggestedQuantity = 0,
            dataQuality = "OK",
            reason = "прогрев",
            processingTimeMs = 1,
            eventId = "recommendation-1"
        )
    }
}
