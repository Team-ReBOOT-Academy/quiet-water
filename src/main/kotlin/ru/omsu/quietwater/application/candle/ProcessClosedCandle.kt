package ru.omsu.quietwater.application.candle

import ru.omsu.quietwater.application.port.outbound.InstrumentWindowStore
import ru.omsu.quietwater.application.port.outbound.RecommendationPublisher
import ru.omsu.quietwater.application.port.outbound.RunStateStore
import ru.omsu.quietwater.domain.recommendation.Recommendation
import ru.omsu.quietwater.domain.strategy.StackedIntradayStrategy
import java.util.UUID

class ProcessClosedCandle(
    private val store: InstrumentWindowStore,
    private val strategy: StackedIntradayStrategy,
    private val publisher: RecommendationPublisher,
    private val runState: RunStateStore? = null,
    private val nanoTime: () -> Long = System::nanoTime,
    private val eventIds: () -> String = { UUID.randomUUID().toString() }
) {

    fun handle(command: ClosedCandleCommand): Recommendation {
        val state = runState
        if (state == null) {
            val recommendation = decide(command)
            publisher.publish(recommendation)
            return recommendation
        }
        state.findBySource(command.sourceEventId)?.let { stored ->
            publishStored(state, stored)
            return stored
        }
        val positions = strategy.exportPositions()
        val journals = strategy.exportJournals()
        val exits = strategy.exportExits()
        val window = store.window(command.candle.runId, command.candle.instrument)
        val recommendation = try {
            state.transaction { work ->
                val existing = work.findBySource(command.sourceEventId)
                if (existing != null) {
                    existing
                } else {
                    val created = decide(command)
                    work.insertCandle(command.candle)
                    work.saveCursor(
                        command.candle.runId,
                        command.candle.instrument.key,
                        command.candle.sequenceNumber
                    )
                    work.replaceAlgorithm(
                        strategy.exportPositions(),
                        strategy.exportJournals(),
                        strategy.exportExits()
                    )
                    work.insertRecommendation(created)
                    created
                }
            }
        } catch (error: Exception) {
            strategy.restore(positions, journals, exits)
            store.replace(command.candle.runId, command.candle.instrument, window)
            throw error
        }
        publishStored(state, recommendation)
        return recommendation
    }

    fun publishPending() {
        val state = runState ?: return
        state.unpublished().forEach { recommendation -> publishStored(state, recommendation) }
    }

    fun restore(window: InstrumentWindowStore, trading: StackedIntradayStrategy, state: RunStateStore) {
        state.candles().forEach { candle -> window.append(candle) }
        trading.restore(state.positions(), state.journals(), state.exits())
    }

    private fun publishStored(state: RunStateStore, recommendation: Recommendation) {
        if (publisher.publish(recommendation)) {
            state.markPublished(recommendation.sourceEventId)
        }
    }

    private fun decide(command: ClosedCandleCommand): Recommendation {
        val startedAt = nanoTime()
        store.append(command.candle)
        val decision = strategy.decide(store.window(command.candle.runId, command.candle.instrument))
        val processingTimeMs = ((nanoTime() - startedAt).coerceAtLeast(0L)) / NANOS_IN_MILLISECOND
        return Recommendation(
            sourceEventId = command.sourceEventId,
            correlationId = command.correlationId?.takeIf { it.isNotBlank() } ?: command.candle.runId,
            instrument = command.candle.instrument,
            runId = command.candle.runId,
            sequenceNumber = command.candle.sequenceNumber,
            signal = decision.signal,
            confidence = decision.confidence,
            suggestedQuantity = decision.suggestedQuantity,
            dataQuality = decision.dataQuality,
            reason = decision.reason,
            processingTimeMs = processingTimeMs,
            metadata = decision.metadata,
            eventId = eventIds()
        )
    }

    private companion object {
        const val NANOS_IN_MILLISECOND: Long = 1_000_000L
    }
}
