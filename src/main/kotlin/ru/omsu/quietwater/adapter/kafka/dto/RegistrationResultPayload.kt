package ru.omsu.quietwater.adapter.kafka.dto

import kotlinx.serialization.Serializable

@Serializable
data class RegistrationResultPayload(
    val secretKey: String? = null,
    val accountId: String? = null,
    val accountName: String? = null,
    val groupId: String? = null,
    val strategyId: String? = null,
    val serviceName: String? = null,
    val status: String? = null,
    val reason: String? = null
)
