package ru.omsu.quietwater.adapter.persistence

import com.typesafe.config.ConfigFactory
import ru.omsu.quietwater.adapter.config.EnvConfig
import ru.omsu.quietwater.application.candle.ClosedCandleCommand
import ru.omsu.quietwater.application.candle.ProcessClosedCandle
import ru.omsu.quietwater.application.port.outbound.RecommendationPublisher
import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.candle.Instrument
import ru.omsu.quietwater.domain.expert.StackParameters
import ru.omsu.quietwater.domain.recommendation.Recommendation
import ru.omsu.quietwater.domain.strategy.StackedIntradayStrategy
import ru.omsu.quietwater.domain.walkforward.WalkForwardParameters
import java.net.ServerSocket
import java.sql.DriverManager
import java.time.Duration
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PostgresStateCoverageTest {

    @Test
    fun postgresStateReadsCursorUnpublishedAndPing() {
        val docker = ProcessBuilder("docker", "info").redirectErrorStream(true).start()
        docker.inputStream.readBytes()
        org.junit.jupiter.api.Assumptions.assumeTrue(docker.waitFor() == 0, "docker is not running")
        val container = "qw-pg-coverage-${System.currentTimeMillis()}"
        val started = ProcessBuilder(
            "docker", "run", "-d", "--name", container,
            "-e", "POSTGRES_USER=quiet",
            "-e", "POSTGRES_PASSWORD=quiet",
            "-e", "POSTGRES_DB=quiet_water",
            "-p", "127.0.0.1::5432",
            "postgres:17"
        ).redirectErrorStream(true).start()
        val dockerOutput = started.inputStream.readBytes().decodeToString()
        assertEquals(0, started.waitFor(), dockerOutput)
        try {
            val port = hostPort(container)
            val jdbcUrl = "jdbc:postgresql://127.0.0.1:$port/quiet_water"
            waitUntilPostgresAccepts(jdbcUrl)
            val database = DatabaseRuntime(
                EnvConfig(
                    config = ConfigFactory.load().resolve(),
                    environment = mapOf(
                        "DATABASE_JDBC_URL" to jdbcUrl,
                        "DATABASE_USER" to "quiet",
                        "DATABASE_PASSWORD" to "quiet"
                    )
                )
            )
            try {
                assertTrue(database.migrate())
                assertEquals("database", database.componentName)
                assertTrue(database.inspect().details.contains("up"))
                val state = checkNotNull(database.store)
                assertTrue(state.ping())
                assertNull(state.lastSequence("run-1", "SBER"))
                assertNull(state.findBySource("missing"))
                val processor = ProcessClosedCandle(
                    store = InMemoryInstrumentWindowStore(16),
                    strategy = strategy(),
                    publisher = object : RecommendationPublisher {
                        override fun publish(recommendation: Recommendation): Boolean = false
                    },
                    runState = state
                )
                processor.handle(
                    ClosedCandleCommand(
                        sourceEventId = "evt-1",
                        correlationId = "run-1",
                        candle = Candle(
                            instrument = Instrument("SBER"),
                            sequenceNumber = 1,
                            open = 10.0,
                            high = 10.0,
                            low = 10.0,
                            close = 10.0,
                            volume = 1.0,
                            runId = "run-1",
                            tradingDate = "2026-04-01"
                        )
                    )
                )
                assertEquals(1L, state.lastSequence("run-1", "SBER"))
                assertEquals(1, state.unpublished().size)
                assertNotNull(state.findBySource("evt-1"))
                state.markPublished("evt-1")
                assertTrue(state.unpublished().isEmpty())
                assertTrue(state.candles().isNotEmpty())
                state.positions()
                state.journals()
                state.exits()
                state.transaction { work ->
                    work.insertCandle(
                        Candle(
                            instrument = Instrument("SBER"),
                            sequenceNumber = 2,
                            open = 11.0,
                            high = 12.0,
                            low = 10.0,
                            close = 11.5,
                            volume = 2.0,
                            runId = "run-1",
                            candleTime = "2026-04-01T10:00:00Z",
                            tradingDate = "2026-04-01",
                            sessionPhase = "MAIN_SESSION",
                            timeframe = "1m"
                        )
                    )
                    work.replaceAlgorithm(
                        positions = listOf(
                            ru.omsu.quietwater.domain.strategy.StoredPosition(
                                runId = "run-1",
                                instrument = "SBER",
                                tradingDate = "2026-04-01",
                                lots = 1,
                                entrySequence = 2,
                                stop = 9.0,
                                target = 15.0
                            ),
                            ru.omsu.quietwater.domain.strategy.StoredPosition(
                                runId = "run-1",
                                instrument = "GAZP",
                                tradingDate = "",
                                lots = -1,
                                entrySequence = 3,
                                stop = null,
                                target = null
                            )
                        ),
                        journals = mapOf("run-1|SBER" to mapOf("reversion" to listOf(1.0, -0.2))),
                        exits = mapOf("run-1|SBER" to setOf("reversion|2026-04-01|2"))
                    )
                }
                assertEquals(2, state.positions().size)
                assertTrue(state.positions().any { it.stop == 9.0 && it.target == 15.0 })
                assertTrue(state.positions().any { it.stop == null && it.target == null })
                assertTrue(state.journals().isNotEmpty())
                assertTrue(state.exits().isNotEmpty())
                assertTrue(state.candles().any { it.candleTime == "2026-04-01T10:00:00Z" })
                val hidden = object : ru.omsu.quietwater.application.port.outbound.RunStateStore by state {
                    private var first = true
                    override fun findBySource(sourceEventId: String): ru.omsu.quietwater.domain.recommendation.Recommendation? {
                        if (first) {
                            first = false
                            return null
                        }
                        return state.findBySource(sourceEventId)
                    }
                }
                val replay = ProcessClosedCandle(
                    store = InMemoryInstrumentWindowStore(16),
                    strategy = strategy(),
                    publisher = object : RecommendationPublisher {
                        override fun publish(recommendation: Recommendation): Boolean = true
                    },
                    runState = hidden
                )
                replay.handle(
                    ClosedCandleCommand(
                        sourceEventId = "evt-1",
                        correlationId = "run-1",
                        candle = Candle(
                            instrument = Instrument("SBER"),
                            sequenceNumber = 1,
                            open = 10.0,
                            high = 10.0,
                            low = 10.0,
                            close = 10.0,
                            volume = 1.0,
                            runId = "run-1"
                        )
                    )
                )
                assertFailsWithState(state)
            } finally {
                database.close()
            }

            val broken = DatabaseRuntime(
                EnvConfig(
                    config = ConfigFactory.load().resolve(),
                    environment = mapOf(
                        "DATABASE_JDBC_URL" to "jdbc:postgresql://127.0.0.1:1/missing",
                        "DATABASE_USER" to "quiet",
                        "DATABASE_PASSWORD" to "quiet"
                    )
                )
            )
            try {
                assertTrue(!broken.migrate())
                assertTrue(broken.inspect().status.name == "DOWN")
            } finally {
                broken.close()
            }
        } finally {
            ProcessBuilder("docker", "rm", "-f", container).redirectErrorStream(true).start().waitFor()
        }
    }

    private fun assertFailsWithState(state: ru.omsu.quietwater.application.port.outbound.RunStateStore) {
        assertFailsWith<ru.omsu.quietwater.application.port.outbound.StateNotSaved> {
            state.transaction { error("forced rollback") }
        }
    }

    private fun strategy(): StackedIntradayStrategy {
        return StackedIntradayStrategy(
            parameters = WalkForwardParameters(5, 3, 1, 4, 0.55, 3, 30, 70),
            stackParameters = StackParameters(
                emaPeriod = 100,
                emaFastPeriod = 50,
                bollingerPeriod = 50,
                bollingerMultiplier = 2.0,
                macdFast = 12,
                macdSlow = 40,
                macdSignal = 9,
                higherFactor = 5,
                higherEmaPeriod = 20,
                volumeLookback = 20,
                rangeLookback = 20,
                minResolved = 1,
                dojiBodyRatio = 0.1,
                vwapBand = 2.0,
                vwapMinimum = 100,
                squeezeLookback = 50,
                squeezeRatio = 0.5,
                emaTrendPeriod = 200,
                grabLookback = 45
            )
        )
    }

    private fun hostPort(container: String): Int {
        repeat(30) {
            val process = ProcessBuilder("docker", "port", container, "5432").redirectErrorStream(true).start()
            val output = process.inputStream.readBytes().decodeToString()
            process.waitFor()
            val port = output.lineSequence()
                .map { line -> line.substringAfterLast(':').trim().toIntOrNull() }
                .filterNotNull()
                .firstOrNull()
            if (port != null) {
                return port
            }
            Thread.sleep(200)
        }
        error("PostgreSQL не опубликовал порт")
    }

    private fun waitUntilPostgresAccepts(jdbcUrl: String) {
        val deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos()
        var last: Exception? = null
        while (System.nanoTime() < deadline) {
            try {
                DriverManager.getConnection(jdbcUrl, "quiet", "quiet").use { connection ->
                    connection.createStatement().use { it.execute("SELECT 1") }
                }
                return
            } catch (error: Exception) {
                last = error
                Thread.sleep(300)
            }
        }
        throw last ?: IllegalStateException(jdbcUrl)
    }

    @Suppress("unused")
    private fun freePort(): Int = ServerSocket(0).use { it.localPort }
}
