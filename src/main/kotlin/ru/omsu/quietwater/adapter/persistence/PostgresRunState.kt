package ru.omsu.quietwater.adapter.persistence

import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import ru.omsu.quietwater.application.port.outbound.RunStateStore
import ru.omsu.quietwater.application.port.outbound.RunStateWork
import ru.omsu.quietwater.application.port.outbound.StateNotSaved
import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.candle.Instrument
import ru.omsu.quietwater.domain.recommendation.Recommendation
import ru.omsu.quietwater.domain.signal.Signal
import ru.omsu.quietwater.domain.strategy.StoredPosition
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Types
import javax.sql.DataSource

class PostgresRunState(
    private val dataSource: DataSource
) : RunStateStore {
    private val json = Json { ignoreUnknownKeys = true }
    private val metadataSerializer: KSerializer<Map<String, String>> =
        MapSerializer(String.serializer(), String.serializer())

    override fun findBySource(sourceEventId: String): Recommendation? {
        return dataSource.connection.use { connection ->
            connection.prepareStatement(SELECT_RECOMMENDATION).use { statement ->
                statement.setString(1, sourceEventId)
                statement.executeQuery().use { rows -> if (rows.next()) readRecommendation(rows) else null }
            }
        }
    }

    override fun candles(): List<Candle> {
        return dataSource.connection.use { connection ->
            connection.prepareStatement(SELECT_CANDLES).use { statement ->
                statement.executeQuery().use { rows ->
                    val candles = mutableListOf<Candle>()
                    while (rows.next()) {
                        candles += Candle(
                            instrument = Instrument(rows.getString("instrument")),
                            sequenceNumber = rows.getLong("sequence_number"),
                            open = rows.getDouble("open_price"),
                            high = rows.getDouble("high_price"),
                            low = rows.getDouble("low_price"),
                            close = rows.getDouble("close_price"),
                            volume = rows.getDouble("volume"),
                            runId = rows.getString("run_id"),
                            candleTime = blankToNull(rows.getString("candle_time")),
                            tradingDate = blankToNull(rows.getString("trading_date")),
                            sessionPhase = blankToNull(rows.getString("session_phase")),
                            timeframe = blankToNull(rows.getString("timeframe"))
                        )
                    }
                    candles
                }
            }
        }
    }

    override fun positions(): List<StoredPosition> {
        return dataSource.connection.use { connection ->
            connection.prepareStatement(SELECT_POSITIONS).use { statement ->
                statement.executeQuery().use { rows ->
                    val positions = mutableListOf<StoredPosition>()
                    while (rows.next()) {
                        positions += StoredPosition(
                            runId = rows.getString("run_id"),
                            instrument = rows.getString("instrument"),
                            tradingDate = rows.getString("trading_date"),
                            lots = rows.getInt("lots"),
                            entrySequence = rows.getLong("entry_sequence"),
                            stop = rows.getDouble("stop_price").takeUnless { rows.wasNull() },
                            target = rows.getDouble("target_price").takeUnless { rows.wasNull() }
                        )
                    }
                    positions
                }
            }
        }
    }

    override fun journals(): Map<String, Map<String, List<Double>>> {
        return dataSource.connection.use { connection ->
            connection.prepareStatement(SELECT_JOURNALS).use { statement ->
                statement.executeQuery().use { rows ->
                    val journals = mutableMapOf<String, MutableMap<String, List<Double>>>()
                    while (rows.next()) {
                        val key = instrumentKey(rows.getString("run_id"), rows.getString("instrument"))
                        val values = (rows.getArray("results").array as Array<*>).map { value -> (value as Number).toDouble() }
                        journals.getOrPut(key) { mutableMapOf() }[rows.getString("camp")] = values
                    }
                    journals
                }
            }
        }
    }

    override fun exits(): Map<String, Set<String>> {
        return dataSource.connection.use { connection ->
            connection.prepareStatement(SELECT_EXITS).use { statement ->
                statement.executeQuery().use { rows ->
                    val exits = mutableMapOf<String, MutableSet<String>>()
                    while (rows.next()) {
                        val key = instrumentKey(rows.getString("run_id"), rows.getString("instrument"))
                        exits.getOrPut(key) { mutableSetOf() } += rows.getString("exit_id")
                    }
                    exits
                }
            }
        }
    }

    override fun lastSequence(runId: String, instrument: String): Long? {
        return dataSource.connection.use { connection ->
            connection.prepareStatement(SELECT_CURSOR).use { statement ->
                statement.setString(1, runId)
                statement.setString(2, instrument)
                statement.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else null }
            }
        }
    }

    override fun unpublished(): List<Recommendation> {
        return dataSource.connection.use { connection ->
            connection.prepareStatement(SELECT_UNPUBLISHED).use { statement ->
                statement.executeQuery().use { rows ->
                    val recommendations = mutableListOf<Recommendation>()
                    while (rows.next()) {
                        recommendations += readRecommendation(rows)
                    }
                    recommendations
                }
            }
        }
    }

    override fun markPublished(sourceEventId: String) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(MARK_PUBLISHED).use { statement ->
                statement.setString(1, sourceEventId)
                statement.executeUpdate()
            }
        }
    }

    override fun ping(): Boolean {
        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT 1").use { statement ->
                statement.executeQuery().use { rows -> rows.next() }
            }
        }
        return true
    }

    override fun <T> transaction(body: (RunStateWork) -> T): T {
        return dataSource.connection.use { connection ->
            val previous = connection.autoCommit
            connection.autoCommit = false
            try {
                val value = body(PostgresWork(connection, json, metadataSerializer))
                connection.commit()
                value
            } catch (error: Exception) {
                rollbackQuietly(connection, error)
                throw StateNotSaved(error)
            } finally {
                connection.autoCommit = previous
            }
        }
    }

    private fun readRecommendation(rows: ResultSet): Recommendation {
        return Recommendation(
            sourceEventId = rows.getString("source_event_id"),
            correlationId = rows.getString("correlation_id"),
            instrument = Instrument(rows.getString("instrument")),
            runId = rows.getString("run_id"),
            sequenceNumber = rows.getLong("sequence_number"),
            signal = Signal.valueOf(rows.getString("signal")),
            confidence = rows.getDouble("confidence"),
            suggestedQuantity = rows.getInt("suggested_quantity"),
            dataQuality = rows.getString("data_quality"),
            reason = rows.getString("reason"),
            processingTimeMs = rows.getLong("processing_time_ms"),
            metadata = json.decodeFromString(metadataSerializer, rows.getString("metadata")),
            eventId = rows.getString("event_id")
        )
    }

    private fun instrumentKey(runId: String, instrument: String): String = "$runId|$instrument"

    private fun blankToNull(value: String?): String? = value?.takeIf { it.isNotEmpty() }

    private fun rollbackQuietly(connection: Connection, error: Exception) {
        try {
            connection.rollback()
        } catch (rollback: Exception) {
            error.addSuppressed(rollback)
        }
    }

    private class PostgresWork(
        private val connection: Connection,
        private val json: Json,
        private val metadataSerializer: KSerializer<Map<String, String>>
    ) : RunStateWork {
        override fun findBySource(sourceEventId: String): Recommendation? {
            connection.prepareStatement(SELECT_RECOMMENDATION).use { statement ->
                statement.setString(1, sourceEventId)
                statement.executeQuery().use { rows ->
                    return if (rows.next()) readRecommendation(rows) else null
                }
            }
        }

        override fun insertCandle(candle: Candle) {
            connection.prepareStatement(INSERT_CANDLE).use { statement ->
                statement.setString(1, candle.runId)
                statement.setString(2, candle.instrument.key)
                statement.setString(3, candle.tradingDate.orEmpty())
                statement.setLong(4, candle.sequenceNumber)
                statement.setDouble(5, candle.open)
                statement.setDouble(6, candle.high)
                statement.setDouble(7, candle.low)
                statement.setDouble(8, candle.close)
                statement.setDouble(9, candle.volume)
                statement.setString(10, candle.candleTime)
                statement.setString(11, candle.sessionPhase)
                statement.setString(12, candle.timeframe)
                statement.executeUpdate()
            }
        }

        override fun saveCursor(runId: String, instrument: String, sequenceNumber: Long) {
            connection.prepareStatement(UPSERT_CURSOR).use { statement ->
                statement.setString(1, runId)
                statement.setString(2, instrument)
                statement.setLong(3, sequenceNumber)
                statement.setLong(4, sequenceNumber)
                statement.executeUpdate()
            }
        }

        override fun replaceAlgorithm(
            positions: List<StoredPosition>,
            journals: Map<String, Map<String, List<Double>>>,
            exits: Map<String, Set<String>>
        ) {
            connection.prepareStatement("DELETE FROM strategy_position").use { it.executeUpdate() }
            connection.prepareStatement("DELETE FROM camp_journal").use { it.executeUpdate() }
            connection.prepareStatement("DELETE FROM camp_exit").use { it.executeUpdate() }
            connection.prepareStatement(INSERT_POSITION).use { statement ->
                positions.forEach { position ->
                    statement.setString(1, position.runId)
                    statement.setString(2, position.instrument)
                    statement.setString(3, position.tradingDate)
                    statement.setInt(4, position.lots)
                    statement.setLong(5, position.entrySequence)
                    if (position.stop == null) statement.setNull(6, Types.DOUBLE) else statement.setDouble(6, position.stop)
                    if (position.target == null) statement.setNull(7, Types.DOUBLE) else statement.setDouble(7, position.target)
                    statement.addBatch()
                }
                statement.executeBatch()
            }
            connection.prepareStatement(INSERT_JOURNAL).use { statement ->
                journals.forEach { (key, camps) ->
                    val runId = key.substringBeforeLast('|')
                    val instrument = key.substringAfterLast('|')
                    camps.forEach { (camp, results) ->
                        statement.setString(1, runId)
                        statement.setString(2, instrument)
                        statement.setString(3, camp)
                        statement.setArray(4, connection.createArrayOf("float8", results.toTypedArray()))
                        statement.addBatch()
                    }
                }
                statement.executeBatch()
            }
            connection.prepareStatement(INSERT_EXIT).use { statement ->
                exits.forEach { (key, ids) ->
                    val runId = key.substringBeforeLast('|')
                    val instrument = key.substringAfterLast('|')
                    ids.forEach { exitId ->
                        statement.setString(1, runId)
                        statement.setString(2, instrument)
                        statement.setString(3, exitId)
                        statement.addBatch()
                    }
                }
                statement.executeBatch()
            }
        }

        override fun insertRecommendation(recommendation: Recommendation) {
            connection.prepareStatement(INSERT_RECOMMENDATION).use { statement ->
                statement.setString(1, recommendation.sourceEventId)
                statement.setString(2, recommendation.eventId)
                statement.setString(3, recommendation.correlationId)
                statement.setString(4, recommendation.runId)
                statement.setString(5, recommendation.instrument.key)
                statement.setLong(6, recommendation.sequenceNumber)
                statement.setString(7, recommendation.signal.name)
                statement.setDouble(8, recommendation.confidence)
                statement.setInt(9, recommendation.suggestedQuantity)
                statement.setString(10, recommendation.dataQuality)
                statement.setString(11, recommendation.reason)
                statement.setLong(12, recommendation.processingTimeMs)
                statement.setString(13, json.encodeToString(metadataSerializer, recommendation.metadata))
                statement.executeUpdate()
            }
        }

        private fun readRecommendation(rows: ResultSet): Recommendation {
            return Recommendation(
                sourceEventId = rows.getString("source_event_id"),
                correlationId = rows.getString("correlation_id"),
                instrument = Instrument(rows.getString("instrument")),
                runId = rows.getString("run_id"),
                sequenceNumber = rows.getLong("sequence_number"),
                signal = Signal.valueOf(rows.getString("signal")),
                confidence = rows.getDouble("confidence"),
                suggestedQuantity = rows.getInt("suggested_quantity"),
                dataQuality = rows.getString("data_quality"),
                reason = rows.getString("reason"),
                processingTimeMs = rows.getLong("processing_time_ms"),
                metadata = json.decodeFromString(metadataSerializer, rows.getString("metadata")),
                eventId = rows.getString("event_id")
            )
        }
    }

    private companion object {
        const val SELECT_RECOMMENDATION: String = """
            SELECT source_event_id, event_id, correlation_id, run_id, instrument, sequence_number,
                   signal, confidence, suggested_quantity, data_quality, reason, processing_time_ms, metadata
            FROM recommendation_outbox WHERE source_event_id = ?
        """
        const val SELECT_UNPUBLISHED: String = """
            SELECT source_event_id, event_id, correlation_id, run_id, instrument, sequence_number,
                   signal, confidence, suggested_quantity, data_quality, reason, processing_time_ms, metadata
            FROM recommendation_outbox WHERE published = false ORDER BY sequence_number
        """
        const val SELECT_CANDLES: String = """
            SELECT run_id, instrument, trading_date, sequence_number, open_price, high_price, low_price,
                   close_price, volume, candle_time, session_phase, timeframe
            FROM stored_candle ORDER BY trading_date, sequence_number
        """
        const val SELECT_POSITIONS: String = """
            SELECT run_id, instrument, trading_date, lots, entry_sequence, stop_price, target_price
            FROM strategy_position
        """
        const val SELECT_JOURNALS: String = "SELECT run_id, instrument, camp, results FROM camp_journal"
        const val SELECT_EXITS: String = "SELECT run_id, instrument, exit_id FROM camp_exit"
        const val SELECT_CURSOR: String = """
            SELECT last_sequence_number FROM instrument_cursor WHERE run_id = ? AND instrument = ?
        """
        const val MARK_PUBLISHED: String = """
            UPDATE recommendation_outbox SET published = true WHERE source_event_id = ?
        """
        const val INSERT_CANDLE: String = """
            INSERT INTO stored_candle (
                run_id, instrument, trading_date, sequence_number, open_price, high_price, low_price,
                close_price, volume, candle_time, session_phase, timeframe
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (run_id, instrument, trading_date, sequence_number) DO NOTHING
        """
        const val UPSERT_CURSOR: String = """
            INSERT INTO instrument_cursor (run_id, instrument, last_sequence_number)
            VALUES (?, ?, ?)
            ON CONFLICT (run_id, instrument) DO UPDATE
            SET last_sequence_number = GREATEST(instrument_cursor.last_sequence_number, ?)
        """
        const val INSERT_POSITION: String = """
            INSERT INTO strategy_position (
                run_id, instrument, trading_date, lots, entry_sequence, stop_price, target_price
            ) VALUES (?, ?, ?, ?, ?, ?, ?)
        """
        const val INSERT_JOURNAL: String = """
            INSERT INTO camp_journal (run_id, instrument, camp, results) VALUES (?, ?, ?, ?)
        """
        const val INSERT_EXIT: String = """
            INSERT INTO camp_exit (run_id, instrument, exit_id) VALUES (?, ?, ?)
        """
        const val INSERT_RECOMMENDATION: String = """
            INSERT INTO recommendation_outbox (
                source_event_id, event_id, correlation_id, run_id, instrument, sequence_number,
                signal, confidence, suggested_quantity, data_quality, reason, processing_time_ms, metadata
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """
    }
}
