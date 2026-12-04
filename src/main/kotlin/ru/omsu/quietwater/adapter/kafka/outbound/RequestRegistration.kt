package ru.omsu.quietwater.adapter.kafka.outbound

import ru.omsu.quietwater.adapter.config.EnvConfig
import ru.omsu.quietwater.adapter.kafka.PlatformEventCodec
import ru.omsu.quietwater.adapter.kafka.dto.RegistrationRequestPayload
import ru.omsu.quietwater.adapter.logging.StructuredLog
import ru.omsu.quietwater.application.port.outbound.OutboundSender
import ru.omsu.quietwater.application.registration.RegistrationPhase
import ru.omsu.quietwater.application.registration.RegistrationSession
import java.time.Instant
import java.util.UUID

class RequestRegistration(
    private val config: EnvConfig,
    private val session: RegistrationSession,
    private val sender: OutboundSender,
    private val codec: PlatformEventCodec,
    private val log: StructuredLog,
    private val ids: () -> String = { UUID.randomUUID().toString() },
    private val clock: () -> Instant = Instant::now
) {

    fun sendIfNeeded() {
        if (session.phase() != RegistrationPhase.PENDING) {
            return
        }
        val eventId = ids()
        session.noteRequest(eventId)
        val envelope = codec.envelope(
            eventType = config.events.registrationRequest,
            producer = config.serviceName,
            schemaVersion = config.events.schemaVersion,
            payload = RegistrationRequestPayload(
                secretKey = config.registrationSecretKey,
                accountId = config.accountId,
                accountName = config.displayName,
                groupId = config.studyGroup,
                strategyId = config.strategyId,
                strategyName = config.strategyName,
                serviceName = config.serviceName,
                description = config.serviceDescription
            ),
            serializer = RegistrationRequestPayload.serializer(),
            eventId = eventId,
            occurredAt = clock().toString(),
            correlationId = eventId
        )
        sender.send(config.registrationTopic, config.serviceName, codec.encode(envelope))
        log.info(
            "registration.request",
            mapOf(
                "accountId" to config.accountId,
                "accountName" to config.displayName,
                "groupId" to config.studyGroup,
                "strategyId" to config.strategyId,
                "strategyName" to config.strategyName,
                "service" to config.serviceName,
                "topic" to config.registrationTopic,
                "eventId" to eventId
            )
        )
    }
}
