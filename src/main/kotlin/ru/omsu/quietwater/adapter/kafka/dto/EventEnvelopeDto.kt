package ru.omsu.quietwater.adapter.kafka.dto

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import java.time.Instant

@Serializable
data class EventEnvelopeDto(
    val eventId: String,
    val eventType: String,
    val schemaVersion: String,
    @Serializable(with = OccurredAtSerializer::class)
    val occurredAt: String,
    val correlationId: String? = null,
    val causationId: String? = null,
    val producer: String,
    val payload: JsonElement
)

object OccurredAtSerializer : KSerializer<String> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("occurredAt", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: String) {
        encoder.encodeString(value)
    }

    override fun deserialize(decoder: Decoder): String {
        val jsonDecoder = decoder as? JsonDecoder ?: return decoder.decodeString()
        val element = jsonDecoder.decodeJsonElement()
        val primitive = element as? JsonPrimitive ?: return element.toString()
        if (primitive.isString) {
            return primitive.content
        }
        val epoch = primitive.doubleOrNull ?: return primitive.content
        val millis = if (epoch > MILLIS_THRESHOLD) epoch else epoch * MILLIS_IN_SECOND
        return Instant.ofEpochMilli(millis.toLong()).toString()
    }

    private const val MILLIS_THRESHOLD: Double = 10_000_000_000.0
    private const val MILLIS_IN_SECOND: Double = 1000.0
}
