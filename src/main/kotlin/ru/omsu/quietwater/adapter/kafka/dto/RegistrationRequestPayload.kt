package ru.omsu.quietwater.adapter.kafka.dto

import kotlinx.serialization.Serializable

@Serializable
data class RegistrationRequestPayload(
    val secretKey: String,
    val accountId: String,
    val accountName: String,
    val groupId: String,
    val strategyId: String,
    val strategyName: String,
    val serviceName: String,
    val description: String
)
