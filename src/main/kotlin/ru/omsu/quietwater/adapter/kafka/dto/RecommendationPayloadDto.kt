package ru.omsu.quietwater.adapter.kafka.dto

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data class RecommendationPayloadDto(
    val recommendationId: String,
    val sourceEventId: String,
    val runId: String,
    val secretKey: String,
    val strategyId: String,
    val accountId: String,
    val groupId: String,
    val instrument: String,
    val sequenceNumber: Long,
    val signal: String,
    val confidence: Double,
    val suggestedQuantity: Int,
    val dataQuality: String,
    val reason: String,
    val processingTimeMs: Long,
    val metadata: JsonObject = JsonObject(emptyMap())
)
