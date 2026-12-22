package ru.omsu.quietwater.application

import ru.omsu.quietwater.application.health.GetHealthStatus
import ru.omsu.quietwater.application.port.outbound.ComponentStatus
import ru.omsu.quietwater.application.port.outbound.HealthProbe
import ru.omsu.quietwater.application.port.outbound.OverallStatus
import ru.omsu.quietwater.application.port.outbound.ProbeResult
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class GetHealthStatusTest {

    @Test
    fun downComponentMakesProcessDegraded() {
        val useCase = GetHealthStatus(
            serviceName = "quiet-water",
            serviceVersion = "1.0.0",
            probes = listOf(
                object : HealthProbe {
                    override val componentName: String = "kafka"
                    override fun inspect(): ProbeResult {
                        return ProbeResult(ComponentStatus.DOWN, "broker is not configured")
                    }
                }
            )
        )

        val snapshot = useCase.execute()

        assertEquals(OverallStatus.DEGRADED, snapshot.status)
        assertEquals("quiet-water", snapshot.service)
        assertEquals(ComponentStatus.DOWN, snapshot.components.getValue("kafka").status)
    }

    @Test
    fun unconfiguredDatabaseLeavesProcessUp() {
        val useCase = GetHealthStatus(
            serviceName = "quiet-water",
            serviceVersion = "1.0.0",
            probes = listOf(
                probe("kafka", ComponentStatus.UP, "соединение есть"),
                probe("database", ComponentStatus.DOWN, "database is not configured", countsTowardOverall = false)
            )
        )

        val snapshot = useCase.execute()

        assertEquals(OverallStatus.UP, snapshot.status)
        assertEquals(ComponentStatus.DOWN, snapshot.components.getValue("database").status)
        assertEquals("database is not configured", snapshot.components.getValue("database").details)
    }

    @Test
    fun configuredDatabaseDownMakesProcessDegraded() {
        val useCase = GetHealthStatus(
            serviceName = "quiet-water",
            serviceVersion = "1.0.0",
            probes = listOf(
                probe("kafka", ComponentStatus.UP, "соединение есть"),
                probe("database", ComponentStatus.DOWN, "database is unavailable")
            )
        )

        val snapshot = useCase.execute()

        assertEquals(OverallStatus.DEGRADED, snapshot.status)
        assertEquals(ComponentStatus.DOWN, snapshot.components.getValue("database").status)
    }

    private fun probe(
        name: String,
        status: ComponentStatus,
        details: String,
        countsTowardOverall: Boolean = true
    ): HealthProbe {
        return object : HealthProbe {
            override val componentName: String = name
            override fun inspect(): ProbeResult {
                return ProbeResult(status, details, countsTowardOverall)
            }
        }
    }
}
