package ru.omsu.quietwater.adapter.kafka.inbound

import ru.omsu.quietwater.adapter.config.EnvConfig
import ru.omsu.quietwater.adapter.kafka.CandleEventValidator
import ru.omsu.quietwater.adapter.kafka.CandleMessageMapper
import ru.omsu.quietwater.adapter.kafka.PlatformEventCodec
import ru.omsu.quietwater.adapter.kafka.ProcessedEventIds
import ru.omsu.quietwater.adapter.kafka.dto.RegistrationResultPayload
import ru.omsu.quietwater.adapter.logging.StructuredLog
import ru.omsu.quietwater.application.candle.ProcessClosedCandle
import ru.omsu.quietwater.application.registration.RegistrationCredentials
import ru.omsu.quietwater.application.registration.RegistrationSession

class UnreadableEvent(message: String) : IllegalArgumentException(message)

class IncomingEventHandler(
    private val config: EnvConfig,
    private val session: RegistrationSession,
    private val processClosedCandle: ProcessClosedCandle,
    private val mapper: CandleMessageMapper,
    private val codec: PlatformEventCodec,
    private val processed: ProcessedEventIds,
    private val log: StructuredLog
) {

    private val validator = CandleEventValidator(config)
    private val pendingCandles = ArrayDeque<ru.omsu.quietwater.application.candle.ClosedCandleCommand>()

    fun handle(raw: String) {
        val envelope = try {
            codec.decode(raw)
        } catch (error: Exception) {
            throw UnreadableEvent(error.message ?: "unreadable event")
        }
        if (envelope.eventId.isBlank()) {
            throw UnreadableEvent("eventId is blank")
        }
        if (processed.alreadySeen(envelope.eventId)) {
            return
        }
        when (envelope.eventType) {
            config.events.registrationResult -> onRegistrationResult(envelope)
            config.events.candleClosed -> onCandle(envelope)
            config.events.registrationRequest -> Unit
            else -> log.info(
                "event.ignored",
                mapOf("eventType" to envelope.eventType, "sourceEventId" to envelope.eventId)
            )
        }
        processed.remember(envelope.eventId)
    }

    private fun rawPayload(envelope: ru.omsu.quietwater.adapter.kafka.dto.EventEnvelopeDto): RegistrationResultPayload {
        return try {
            codec.payload(envelope, RegistrationResultPayload.serializer())
        } catch (error: Exception) {
            throw UnreadableEvent(error.message ?: "unreadable registration payload")
        }
    }

    private fun onRegistrationResult(envelope: ru.omsu.quietwater.adapter.kafka.dto.EventEnvelopeDto) {
        val payload = rawPayload(envelope)
        if (!addressedToUs(envelope, payload)) {
            ignoreForeignRegistration(envelope)
            return
        }
        val status = payload.status?.trim().orEmpty()
        when {
            status.equals(STATUS_REGISTERED, ignoreCase = true) -> onRegistered(envelope.eventId, payload)
            status.equals(STATUS_REJECTED, ignoreCase = true) -> onRejected(envelope.eventId, payload)
            else -> throw UnreadableEvent("registration result without status")
        }
    }

    private fun onRegistered(eventId: String, payload: RegistrationResultPayload) {
        val accountId = payload.accountId?.trim().orEmpty().ifEmpty { config.accountId }
        val groupId = payload.groupId?.trim().orEmpty().ifEmpty { config.studyGroup }
        val secretKey = config.registrationSecretKey
        val missing = buildList {
            if (accountId.isEmpty()) add("accountId")
            if (groupId.isEmpty()) add("groupId")
            if (secretKey.isEmpty()) add("secretKey")
        }
        if (missing.isNotEmpty()) {
            val reason = "registration result without ${missing.joinToString(", ")}"
            val withheld = pendingCandles.size
            pendingCandles.clear()
            session.reject(reason)
            log.warn(
                "registration.rejected",
                identityFields(eventId) + mapOf(
                    "reason" to reason,
                    "withheldCandles" to withheld.toString()
                )
            )
            return
        }
        session.accept(
            RegistrationCredentials(
                accountId = accountId,
                groupId = groupId,
                secretKey = secretKey
            )
        )
        log.info(
            "registration.accepted",
            identityFields(eventId) + mapOf("accountId" to accountId, "groupId" to groupId, "status" to STATUS_REGISTERED)
        )
        flushPendingCandles()
    }

    private fun onRejected(eventId: String, payload: RegistrationResultPayload) {
        val reason = payload.reason?.trim()?.takeIf { it.isNotEmpty() } ?: config.registrationRejectedFallback
        val withheld = pendingCandles.size
        pendingCandles.clear()
        session.reject(reason)
        log.warn(
            "registration.rejected",
            identityFields(eventId) + mapOf(
                "reason" to reason,
                "withheldCandles" to withheld.toString()
            )
        )
    }

    private fun onCandle(envelope: ru.omsu.quietwater.adapter.kafka.dto.EventEnvelopeDto) {
        val problems = validator.problems(envelope)
        if (problems.isNotEmpty()) {
            throw UnreadableEvent("candle rejected before processing: ${problems.joinToString(", ")}")
        }
        val command = mapper.map(envelope) ?: throw UnreadableEvent("candle payload is incomplete")
        log.info(
            "candle.received",
            mapOf(
                "instrument" to command.candle.instrument.key,
                "runId" to command.candle.runId,
                "sequenceNumber" to command.candle.sequenceNumber.toString(),
                "sourceEventId" to command.sourceEventId
            )
        )
        if (session.canPublish()) {
            processClosedCandle.handle(command)
            return
        }
        if (session.phase() == ru.omsu.quietwater.application.registration.RegistrationPhase.REJECTED) {
            processClosedCandle.handle(command)
            return
        }
        pendingCandles.addLast(command)
    }

    private fun flushPendingCandles() {
        while (pendingCandles.isNotEmpty()) {
            processClosedCandle.handle(pendingCandles.removeFirst())
        }
    }

    private fun addressedToUs(
        envelope: ru.omsu.quietwater.adapter.kafka.dto.EventEnvelopeDto,
        payload: RegistrationResultPayload
    ): Boolean {
        if (session.owns(envelope.correlationId) || session.owns(envelope.causationId)) {
            return true
        }
        val key = payload.secretKey?.trim().orEmpty()
        if (key.isNotEmpty() && key == config.registrationSecretKey) {
            return true
        }
        val accountId = payload.accountId?.trim().orEmpty()
        if (accountId.isNotEmpty() && accountId == config.accountId) {
            return true
        }
        val name = payload.accountName?.trim().orEmpty()
        if (name.isNotEmpty() && name == config.displayName) {
            return true
        }
        val strategyId = payload.strategyId?.trim().orEmpty()
        val serviceName = payload.serviceName?.trim().orEmpty()
        return strategyId.isNotEmpty() && strategyId == config.strategyId &&
            serviceName.isNotEmpty() && serviceName == config.serviceName
    }

    private fun ignoreForeignRegistration(envelope: ru.omsu.quietwater.adapter.kafka.dto.EventEnvelopeDto) {
        log.info(
            "registration.ignored",
            mapOf("eventType" to envelope.eventType, "sourceEventId" to envelope.eventId)
        )
    }

    private companion object {
        const val STATUS_REGISTERED: String = "REGISTERED"
        const val STATUS_REJECTED: String = "REJECTED"
    }

    private fun identityFields(eventId: String): Map<String, String> {
        return mapOf(
            "accountId" to config.accountId,
            "strategyId" to config.strategyId,
            "service" to config.serviceName,
            "sourceEventId" to eventId
        )
    }
}
