package ru.omsu.quietwater.application

import ru.omsu.quietwater.adapter.persistence.InMemoryInstrumentWindowStore
import ru.omsu.quietwater.adapter.persistence.InMemoryRunState
import ru.omsu.quietwater.application.candle.ClosedCandleCommand
import ru.omsu.quietwater.application.candle.ProcessClosedCandle
import ru.omsu.quietwater.application.port.outbound.RecommendationPublisher
import ru.omsu.quietwater.application.port.outbound.RunStateStore
import ru.omsu.quietwater.application.port.outbound.RunStateWork
import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.candle.Instrument
import ru.omsu.quietwater.domain.expert.ExpertReading
import ru.omsu.quietwater.domain.expert.StackParameters
import ru.omsu.quietwater.domain.expert.TradingExpert
import ru.omsu.quietwater.domain.recommendation.Recommendation
import ru.omsu.quietwater.domain.signal.Signal
import ru.omsu.quietwater.domain.strategy.StackedIntradayStrategy
import ru.omsu.quietwater.domain.walkforward.WalkForwardParameters
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RestartRecoveryTest {

    @Test
    fun redeliveryAfterRestartRepeatsTheSameRecommendation() {
        val state = InMemoryRunState()
        val publisher = RecordingPublisher()
        val first = processor(state, publisher)
        var opened: Recommendation? = null
        OPEN_PATH.take(OPEN_INDEX + 1).forEachIndexed { index, close ->
            val recommendation = first.handle(command(index, close))
            if (index == OPEN_INDEX) {
                opened = recommendation
            }
        }
        val saved = opened ?: error("сделка не открылась")

        val restoredWindow = InMemoryInstrumentWindowStore(maxCandlesPerInstrument = 64)
        val restoredStrategy = strategy()
        val second = processor(state, publisher, restoredWindow, restoredStrategy)
        second.restore(restoredWindow, restoredStrategy, state)
        val replay = second.handle(command(OPEN_INDEX, OPEN_PATH[OPEN_INDEX]))

        assertEquals(saved.eventId, replay.eventId)
        assertEquals(saved.signal, replay.signal)
        assertEquals(Signal.BUY, replay.signal)
        assertEquals(10L, state.lastSequence("run-1", "SBER"))
        assertEquals(OPEN_INDEX + 1, restoredWindow.window("run-1", Instrument("SBER")).size)

        val continued = second.handle(command(OPEN_INDEX + 1, OPEN_PATH[OPEN_INDEX + 1], sourceEventId = "evt-next"))
        assertEquals(11L, state.lastSequence("run-1", "SBER"))
        assertEquals(OPEN_INDEX + 2, restoredWindow.window("run-1", Instrument("SBER")).size)
        assertEquals(Signal.HOLD, continued.signal)
        assertTrue(continued.reason.contains("докупка"))
        assertEquals("1", continued.metadata["positionLots"])
        assertEquals(1, restoredStrategy.exportPositions().single().lots)
    }

    @Test
    fun failedPublishKeepsTheCommittedRecommendation() {
        val state = InMemoryRunState()
        var attempts = 0
        val publisher = object : RecommendationPublisher {
            override fun publish(recommendation: Recommendation): Boolean {
                attempts += 1
                if (attempts == 1) {
                    throw IllegalStateException("отправка не удалась")
                }
                return true
            }
        }
        val window = InMemoryInstrumentWindowStore(maxCandlesPerInstrument = 8)
        val trading = strategy()
        val processor = ProcessClosedCandle(
            store = window,
            strategy = trading,
            publisher = publisher,
            runState = state
        )
        val command = command(0, OPEN_PATH[0])

        assertFailsWith<IllegalStateException> { processor.handle(command) }

        assertEquals(1, window.window("run-1", Instrument("SBER")).size)
        val stored = assertNotNull(state.findBySource("evt-1"))
        val replay = processor.handle(command)
        assertEquals(stored.eventId, replay.eventId)
        assertEquals(2, attempts)
    }

    @Test
    fun failedTransactionRestoresTheWindow() {
        val window = InMemoryInstrumentWindowStore(maxCandlesPerInstrument = 8)
        val trading = strategy()
        val processor = ProcessClosedCandle(
            store = window,
            strategy = trading,
            publisher = RecordingPublisher(),
            runState = object : RunStateStore {
                override fun findBySource(sourceEventId: String): Recommendation? = null
                override fun candles() = emptyList<Candle>()
                override fun positions() = emptyList<ru.omsu.quietwater.domain.strategy.StoredPosition>()
                override fun journals() = emptyMap<String, Map<String, List<Double>>>()
                override fun exits() = emptyMap<String, Set<String>>()
                override fun lastSequence(runId: String, instrument: String): Long? = null
                override fun unpublished() = emptyList<Recommendation>()
                override fun markPublished(sourceEventId: String) = Unit
                override fun ping() = true
                override fun <T> transaction(body: (RunStateWork) -> T): T {
                    body(InsertThenFail())
                    error("транзакция должна прерваться на вставке")
                }
            }
        )

        assertFailsWith<IllegalStateException> { processor.handle(command(0, OPEN_PATH[0])) }
        assertEquals(0, window.window("run-1", Instrument("SBER")).size)
    }

    @Test
    fun unpublishedRecommendationIsSentOnTheNextStart() {
        val state = InMemoryRunState()
        var open = false
        val sent = mutableListOf<Recommendation>()
        val publisher = object : RecommendationPublisher {
            override fun publish(recommendation: Recommendation): Boolean {
                if (!open) {
                    return false
                }
                sent += recommendation
                return true
            }
        }
        val processor = ProcessClosedCandle(
            store = InMemoryInstrumentWindowStore(maxCandlesPerInstrument = 8),
            strategy = strategy(),
            publisher = publisher,
            runState = state
        )
        val saved = processor.handle(command(0, OPEN_PATH[0]))

        assertTrue(sent.isEmpty())
        assertEquals(1, state.unpublished().size)

        open = true
        processor.publishPending()

        assertEquals(saved.eventId, sent.single().eventId)
        assertTrue(state.unpublished().isEmpty())
    }

    @Test
    fun migrationDeclaresUniqueSourceEventId() {
        val sql = checkNotNull(
            javaClass.classLoader.getResource("db/migration/V1__candles_recommendations_and_state.sql")
        ).readText()

        assertTrue(sql.contains("source_event_id text PRIMARY KEY"))
        assertTrue(sql.contains("CREATE TABLE stored_candle"))
        assertTrue(sql.contains("CREATE TABLE instrument_cursor"))
        assertTrue(sql.contains("CREATE TABLE strategy_position"))
    }

    private fun processor(
        state: InMemoryRunState,
        publisher: RecordingPublisher,
        window: InMemoryInstrumentWindowStore = InMemoryInstrumentWindowStore(maxCandlesPerInstrument = 64),
        trading: StackedIntradayStrategy = strategy()
    ): ProcessClosedCandle {
        return ProcessClosedCandle(
            store = window,
            strategy = trading,
            publisher = publisher,
            runState = state
        )
    }

    private fun strategy(): StackedIntradayStrategy {
        val signals = List(OPEN_PATH.size) { index ->
            if (index == 1 || index == 4 || index == OPEN_INDEX) Signal.BUY else Signal.HOLD
        }
        return StackedIntradayStrategy(
            parameters = WalkForwardParameters(
                learnSize = 5,
                examSize = 3,
                horizon = 2,
                scoreWindow = 4,
                passThreshold = 0.5,
                rsiPeriod = 3,
                rsiOversold = 30,
                rsiOverbought = 70
            ),
            stackParameters = StackParameters(
                emaPeriod = 100,
                emaFastPeriod = 50,
                bollingerPeriod = 50,
                bollingerMultiplier = 2.0,
                macdFast = 12,
                macdSlow = 40,
                macdSignal = 9,
                higherFactor = 5,
                higherEmaPeriod = 20,
                volumeLookback = 20,
                rangeLookback = 20,
                minResolved = 1,
                dojiBodyRatio = 0.1,
                vwapBand = 2.0,
                vwapMinimum = 100,
                squeezeLookback = 50,
                squeezeRatio = 0.5,
                emaTrendPeriod = 200,
                grabLookback = 45
            ),
            experts = listOf("rsi", "vwap", "trend", "three-soldiers").map { name ->
                ScriptedExpert(name, signals)
            }
        )
    }

    private fun command(index: Int, close: Double, sourceEventId: String = "evt-${index + 1}"): ClosedCandleCommand {
        return ClosedCandleCommand(
            sourceEventId = sourceEventId,
            correlationId = "run-1",
            candle = Candle(
                instrument = Instrument("SBER"),
                sequenceNumber = index.toLong() + 1,
                open = close,
                high = close,
                low = close,
                close = close,
                volume = 1.0,
                runId = "run-1",
                tradingDate = "2026-04-01",
                sessionPhase = "MAIN_SESSION"
            )
        )
    }

    private class InsertThenFail : RunStateWork {
        override fun findBySource(sourceEventId: String): Recommendation? = null
        override fun insertCandle(candle: Candle) {
            throw IllegalStateException("вставка не записана")
        }
        override fun saveCursor(runId: String, instrument: String, sequenceNumber: Long) = Unit
        override fun replaceAlgorithm(
            positions: List<ru.omsu.quietwater.domain.strategy.StoredPosition>,
            journals: Map<String, Map<String, List<Double>>>,
            exits: Map<String, Set<String>>
        ) = Unit
        override fun insertRecommendation(recommendation: Recommendation) = Unit
    }

    private class RecordingPublisher : RecommendationPublisher {
        override fun publish(recommendation: Recommendation): Boolean = true
    }

    private class ScriptedExpert(
        override val name: String,
        private val signals: List<Signal>
    ) : TradingExpert {
        override val minimumCandles: Int = 1

        override fun read(series: List<Candle>): ExpertReading {
            return ExpertReading(name = name, signal = signals[series.lastIndex], ready = true)
        }
    }

    companion object {
        val OPEN_PATH: List<Double> = listOf(10.0, 10.0, 10.0, 11.0, 11.0, 11.0, 12.0, 12.0, 12.0, 13.0, 13.0, 13.0)
        const val OPEN_INDEX: Int = 9
    }
}
