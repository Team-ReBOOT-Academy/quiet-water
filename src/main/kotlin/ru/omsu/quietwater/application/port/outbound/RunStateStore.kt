package ru.omsu.quietwater.application.port.outbound

import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.recommendation.Recommendation
import ru.omsu.quietwater.domain.strategy.StoredPosition

interface RunStateStore {
    fun findBySource(sourceEventId: String): Recommendation?
    fun candles(): List<Candle>
    fun positions(): List<StoredPosition>
    fun journals(): Map<String, Map<String, List<Double>>>
    fun exits(): Map<String, Set<String>>
    fun lastSequence(runId: String, instrument: String): Long?
    fun unpublished(): List<Recommendation>
    fun markPublished(sourceEventId: String)
    fun ping(): Boolean
    fun <T> transaction(body: (RunStateWork) -> T): T
}

interface RunStateWork {
    fun findBySource(sourceEventId: String): Recommendation?
    fun insertCandle(candle: Candle)
    fun saveCursor(runId: String, instrument: String, sequenceNumber: Long)
    fun replaceAlgorithm(
        positions: List<StoredPosition>,
        journals: Map<String, Map<String, List<Double>>>,
        exits: Map<String, Set<String>>
    )
    fun insertRecommendation(recommendation: Recommendation)
}
