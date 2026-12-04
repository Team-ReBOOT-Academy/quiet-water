package ru.omsu.quietwater.adapter.kafka

import org.apache.kafka.common.KafkaException
import ru.omsu.quietwater.adapter.kafka.inbound.RecordDelivery
import ru.omsu.quietwater.adapter.kafka.inbound.UnreadableEvent
import ru.omsu.quietwater.adapter.kafka.inbound.recordDelivery
import ru.omsu.quietwater.application.port.outbound.StateNotSaved
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class RecordDeliveryTest {

    @Test
    fun successfulRecordIsCommitted() {
        assertEquals(RecordDelivery.COMMIT, recordDelivery(error = null, stillRunning = true))
    }

    @Test
    fun brokerAndDatabaseFailuresAreRetriedWithoutACommit() {
        assertEquals(RecordDelivery.RETRY, recordDelivery(KafkaException("broker"), stillRunning = true))
        assertEquals(RecordDelivery.RETRY, recordDelivery(BrokerTemporarilyUnavailable("timeout"), stillRunning = true))
        assertEquals(
            RecordDelivery.RETRY,
            recordDelivery(StateNotSaved(IllegalStateException("база")), stillRunning = true)
        )
    }

    @Test
    fun unreadableRecordIsSkippedAndCommittedWhileTheLoopIsRunning() {
        assertEquals(RecordDelivery.SKIP, recordDelivery(UnreadableEvent("json"), stillRunning = true))
    }

    @Test
    fun shutdownDoesNotCommitTheRecordInHand() {
        assertEquals(RecordDelivery.RETRY, recordDelivery(UnreadableEvent("json"), stillRunning = false))
    }
}
