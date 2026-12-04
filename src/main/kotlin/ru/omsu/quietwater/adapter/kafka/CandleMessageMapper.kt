package ru.omsu.quietwater.adapter.kafka

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import ru.omsu.quietwater.adapter.kafka.dto.EventEnvelopeDto
import ru.omsu.quietwater.application.candle.ClosedCandleCommand
import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.candle.Instrument

class CandleMessageMapper {

    fun map(envelope: EventEnvelopeDto): ClosedCandleCommand? {
        val payload = envelope.payload as? JsonObject 
            ?: runCatching { envelope.payload.jsonObject }.getOrNull()
            ?: return null
        if (envelope.eventId.isBlank()) {
            return null
        }
        val instrument = payload.ticker() ?: return null
        val runId = payload.text(FIELD_RUN_ID) ?: return null
        val sequence = payload.long(FIELD_SEQUENCE) ?: return null
        val open = payload.number(FIELD_OPEN) ?: return null
        val high = payload.number(FIELD_HIGH) ?: return null
        val low = payload.number(FIELD_LOW) ?: return null
        val close = payload.number(FIELD_CLOSE) ?: return null
        val volume = payload.number(FIELD_VOLUME) ?: 0.0
        return ClosedCandleCommand(
            sourceEventId = envelope.eventId,
            correlationId = envelope.correlationId?.trim()?.takeIf { it.isNotEmpty() },
            candle = Candle(
                instrument = Instrument(instrument),
                sequenceNumber = sequence,
                open = open,
                high = high,
                low = low,
                close = close,
                volume = volume,
                runId = runId,
                candleTime = payload.text(FIELD_CANDLE_TIME),
                tradingDate = payload.text(FIELD_TRADING_DATE),
                sessionPhase = payload.text(FIELD_SESSION_PHASE),
                timeframe = payload.text(FIELD_TIMEFRAME)
            )
        )
    }

    private fun JsonObject.ticker(): String? {
        return CandlePayloadFields.ticker(this)
    }

    private fun JsonObject.text(name: String): String? {
        return CandlePayloadFields.text(this, name)
    }

    private fun JsonObject.number(name: String): Double? {
        return CandlePayloadFields.number(this, name)
    }

    private fun JsonObject.long(name: String): Long? {
        return CandlePayloadFields.long(this, name)
    }

    companion object {
        const val FIELD_INSTRUMENT: String = "instrument"
        const val FIELD_TICKER: String = "ticker"
        const val FIELD_RUN_ID: String = "runId"
        const val FIELD_SEQUENCE: String = "sequenceNumber"
        const val FIELD_OPEN: String = "open"
        const val FIELD_HIGH: String = "high"
        const val FIELD_LOW: String = "low"
        const val FIELD_CLOSE: String = "close"
        const val FIELD_VOLUME: String = "volume"
        const val FIELD_CANDLE_TIME: String = "candleTime"
        const val FIELD_TRADING_DATE: String = "tradingDate"
        const val FIELD_SESSION_PHASE: String = "sessionPhase"
        const val FIELD_TIMEFRAME: String = "timeframe"
    }
}

internal object CandlePayloadFields {
    fun ticker(payload: JsonObject): String? {
        val instrument = payload[CandleMessageMapper.FIELD_INSTRUMENT]
        val fromObject = (instrument as? JsonObject)
            ?.get("ticker")
            ?.let { (it as? JsonPrimitive)?.contentOrNull }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        if (fromObject != null) {
            return fromObject
        }
        return text(payload, CandleMessageMapper.FIELD_INSTRUMENT) ?: text(payload, CandleMessageMapper.FIELD_TICKER)
    }

    fun text(payload: JsonObject, name: String): String? {
        val primitive = payload[name] as? JsonPrimitive ?: return null
        if (!primitive.isString) {
            return null
        }
        return primitive.content.trim().takeIf { it.isNotEmpty() }
    }

    fun number(payload: JsonObject, name: String): Double? {
        return (payload[name] as? JsonPrimitive)?.doubleOrNull
    }

    fun long(payload: JsonObject, name: String): Long? {
        return (payload[name] as? JsonPrimitive)?.longOrNull
    }
}
