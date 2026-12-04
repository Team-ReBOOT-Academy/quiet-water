package ru.omsu.quietwater.adapter.persistence

import ru.omsu.quietwater.application.port.outbound.RunStateStore
import ru.omsu.quietwater.application.port.outbound.RunStateWork
import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.recommendation.Recommendation
import ru.omsu.quietwater.domain.strategy.StoredPosition

class InMemoryRunState : RunStateStore, RunStateWork {
    private val recommendations = linkedMapOf<String, Recommendation>()
    private val published = mutableSetOf<String>()
    private val candleRows = mutableListOf<Candle>()
    private val cursors = mutableMapOf<String, Long>()
    private var storedPositions = listOf<StoredPosition>()
    private var storedJournals = mapOf<String, Map<String, List<Double>>>()
    private var storedExits = mapOf<String, Set<String>>()

    override fun findBySource(sourceEventId: String): Recommendation? = recommendations[sourceEventId]

    override fun candles(): List<Candle> = candleRows.toList()

    override fun positions(): List<StoredPosition> = storedPositions

    override fun journals(): Map<String, Map<String, List<Double>>> = storedJournals

    override fun exits(): Map<String, Set<String>> = storedExits

    override fun lastSequence(runId: String, instrument: String): Long? = cursors["$runId|$instrument"]

    override fun unpublished(): List<Recommendation> {
        return recommendations.values.filter { recommendation -> recommendation.sourceEventId !in published }
    }

    override fun markPublished(sourceEventId: String) {
        if (recommendations.containsKey(sourceEventId)) {
            published += sourceEventId
        }
    }

    override fun ping(): Boolean = true

    override fun <T> transaction(body: (RunStateWork) -> T): T {
        val backup = Backup(
            recommendations = LinkedHashMap(recommendations),
            published = published.toMutableSet(),
            candleRows = candleRows.toMutableList(),
            cursors = cursors.toMutableMap(),
            storedPositions = storedPositions,
            storedJournals = storedJournals,
            storedExits = storedExits
        )
        return try {
            body(this)
        } catch (error: RuntimeException) {
            recommendations.clear()
            recommendations.putAll(backup.recommendations)
            published.clear()
            published += backup.published
            candleRows.clear()
            candleRows += backup.candleRows
            cursors.clear()
            cursors.putAll(backup.cursors)
            storedPositions = backup.storedPositions
            storedJournals = backup.storedJournals
            storedExits = backup.storedExits
            throw error
        }
    }

    override fun insertCandle(candle: Candle) {
        val duplicate = candleRows.any { row ->
            row.runId == candle.runId &&
                row.instrument.key == candle.instrument.key &&
                row.tradingDate == candle.tradingDate &&
                row.sequenceNumber == candle.sequenceNumber
        }
        if (!duplicate) {
            candleRows += candle
        }
    }

    override fun saveCursor(runId: String, instrument: String, sequenceNumber: Long) {
        val key = "$runId|$instrument"
        val current = cursors[key]
        if (current == null || sequenceNumber > current) {
            cursors[key] = sequenceNumber
        }
    }

    override fun replaceAlgorithm(
        positions: List<StoredPosition>,
        journals: Map<String, Map<String, List<Double>>>,
        exits: Map<String, Set<String>>
    ) {
        storedPositions = positions
        storedJournals = journals
        storedExits = exits
    }

    override fun insertRecommendation(recommendation: Recommendation) {
        if (recommendations.containsKey(recommendation.sourceEventId)) {
            throw IllegalStateException("sourceEventId уже сохранён")
        }
        recommendations[recommendation.sourceEventId] = recommendation
    }

    private data class Backup(
        val recommendations: LinkedHashMap<String, Recommendation>,
        val published: MutableSet<String>,
        val candleRows: MutableList<Candle>,
        val cursors: MutableMap<String, Long>,
        val storedPositions: List<StoredPosition>,
        val storedJournals: Map<String, Map<String, List<Double>>>,
        val storedExits: Map<String, Set<String>>
    )
}
