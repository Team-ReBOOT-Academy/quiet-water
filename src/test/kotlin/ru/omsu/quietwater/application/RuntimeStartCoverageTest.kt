package ru.omsu.quietwater.application

import com.typesafe.config.ConfigFactory
import ru.omsu.quietwater.adapter.config.EnvConfig
import ru.omsu.quietwater.adapter.persistence.DatabaseRuntime
import ru.omsu.quietwater.adapter.persistence.InMemoryInstrumentWindowStore
import ru.omsu.quietwater.application.candle.ClosedCandleCommand
import ru.omsu.quietwater.application.candle.ProcessClosedCandle
import ru.omsu.quietwater.application.port.outbound.RecommendationPublisher
import ru.omsu.quietwater.application.port.outbound.RunStateStore
import ru.omsu.quietwater.application.port.outbound.RunStateWork
import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.candle.Instrument
import ru.omsu.quietwater.domain.expert.StackParameters
import ru.omsu.quietwater.domain.recommendation.Recommendation
import ru.omsu.quietwater.domain.signal.Signal
import ru.omsu.quietwater.domain.strategy.StackedIntradayStrategy
import ru.omsu.quietwater.domain.walkforward.WalkForwardParameters
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.sql.DriverManager
import java.time.Duration
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RuntimeStartCoverageTest {

    @Test
    fun processClosedCandleReturnsStoredRowFoundInsideTransaction() {
        val stored = recommendation()
        val state = object : RunStateStore {
            override fun findBySource(sourceEventId: String): Recommendation? = null
            override fun candles(): List<Candle> = emptyList()
            override fun positions() = emptyList<ru.omsu.quietwater.domain.strategy.StoredPosition>()
            override fun journals() = emptyMap<String, Map<String, List<Double>>>()
            override fun exits() = emptyMap<String, Set<String>>()
            override fun lastSequence(runId: String, instrument: String): Long? = null
            override fun unpublished(): List<Recommendation> = emptyList()
            override fun markPublished(sourceEventId: String) = Unit
            override fun ping(): Boolean = true
            override fun <T> transaction(body: (RunStateWork) -> T): T {
                return body(
                    object : RunStateWork {
                        override fun findBySource(sourceEventId: String): Recommendation? = stored
                        override fun insertCandle(candle: Candle) = Unit
                        override fun saveCursor(runId: String, instrument: String, sequenceNumber: Long) = Unit
                        override fun replaceAlgorithm(
                            positions: List<ru.omsu.quietwater.domain.strategy.StoredPosition>,
                            journals: Map<String, Map<String, List<Double>>>,
                            exits: Map<String, Set<String>>
                        ) = Unit
                        override fun insertRecommendation(recommendation: Recommendation) = Unit
                    }
                )
            }
        }
        val published = mutableListOf<Recommendation>()
        val processor = ProcessClosedCandle(
            store = InMemoryInstrumentWindowStore(8),
            strategy = strategy(),
            publisher = object : RecommendationPublisher {
                override fun publish(recommendation: Recommendation): Boolean {
                    published += recommendation
                    return true
                }
            },
            runState = state
        )
        val result = processor.handle(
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
        assertEquals(stored.eventId, result.eventId)
        assertEquals(1, published.size)
    }

    @Test
    fun mainStartsWithoutBrokerWhenLocalEnvIsAbsent() {
        org.junit.jupiter.api.Assumptions.assumeTrue(
            System.getenv("KAFKA_BOOTSTRAP_SERVERS").isNullOrBlank(),
            "kafka env is set"
        )
        org.junit.jupiter.api.Assumptions.assumeTrue(
            System.getenv("DATABASE_JDBC_URL").isNullOrBlank(),
            "database env is set"
        )
        val previousDir = System.getProperty("user.dir")
        val isolated = Files.createTempDirectory("quiet-water-main")
        System.setProperty("user.dir", isolated.toString())
        try {
            ServerSocket(8888).use { }
            val thread = Thread({ ru.omsu.quietwater.main() }, "quiet-water-main-coverage")
            thread.isDaemon = true
            thread.start()
            val body = waitForHealth(8888)
            assertTrue(body.contains("quiet-water"))
        } finally {
            System.setProperty("user.dir", previousDir)
        }
    }

    @Test
    fun startServesHealthInsideTheTestJvm() {
        val port = freePort()
        val app = ru.omsu.quietwater.QuietWaterApplication(
            EnvConfig(
                config = ConfigFactory.load().resolve(),
                environment = mapOf(
                    "HTTP_PORT" to port.toString(),
                    "HTTP_HOST" to "127.0.0.1"
                )
            )
        )
        val thread = Thread({ app.start() }, "quiet-water-start-coverage")
        thread.isDaemon = true
        thread.start()
        val body = waitForHealth(port)
        assertTrue(body.contains("quiet-water"))
    }

    @Test
    fun startRestoresStateWhenDatabaseIsConfigured() {
        val docker = ProcessBuilder("docker", "info").redirectErrorStream(true).start()
        docker.inputStream.readBytes()
        org.junit.jupiter.api.Assumptions.assumeTrue(docker.waitFor() == 0, "docker is not running")
        val container = "qw-pg-start-${System.currentTimeMillis()}"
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
            val dbPort = hostPort(container)
            val jdbcUrl = "jdbc:postgresql://127.0.0.1:$dbPort/quiet_water"
            waitUntilPostgresAccepts(jdbcUrl)
            val migrated = DatabaseRuntime(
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
                assertTrue(migrated.migrate())
            } finally {
                migrated.close()
            }
            val port = freePort()
            val app = ru.omsu.quietwater.QuietWaterApplication(
                EnvConfig(
                    config = ConfigFactory.load().resolve(),
                    environment = mapOf(
                        "HTTP_PORT" to port.toString(),
                        "HTTP_HOST" to "127.0.0.1",
                        "DATABASE_JDBC_URL" to jdbcUrl,
                        "DATABASE_USER" to "quiet",
                        "DATABASE_PASSWORD" to "quiet"
                    )
                )
            )
            val thread = Thread({ app.start() }, "quiet-water-db-start-coverage")
            thread.isDaemon = true
            thread.start()
            val body = waitForHealth(port)
            assertTrue(body.contains("database"))
        } finally {
            ProcessBuilder("docker", "rm", "-f", container).redirectErrorStream(true).start().waitFor()
        }
    }

    private fun startProcess(workDir: String, port: Int, database: Map<String, String>?): Process {
        val javaBin = java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java.exe").toString()
        val command = mutableListOf(
            javaBin,
            "-cp",
            System.getProperty("java.class.path"),
            "ru.omsu.quietwater.QuietWaterApplicationKt"
        )
        val builder = ProcessBuilder(command)
            .directory(java.io.File(workDir))
            .redirectErrorStream(true)
        builder.environment()["HTTP_PORT"] = port.toString()
        builder.environment()["HTTP_HOST"] = "127.0.0.1"
        listOf(
            "KAFKA_BOOTSTRAP_SERVERS",
            "KAFKA_USERNAME",
            "KAFKA_PASSWORD",
            "KAFKA_TOPIC",
            "DATABASE_JDBC_URL",
            "DATABASE_USER",
            "DATABASE_PASSWORD"
        ).forEach { builder.environment().remove(it) }
        database?.forEach { (key, value) -> builder.environment()[key] = value }
        return builder.start()
    }

    private fun waitForHealth(port: Int): String {
        val client = HttpClient.newHttpClient()
        val deadline = System.nanoTime() + Duration.ofSeconds(40).toNanos()
        var last: Exception? = null
        while (System.nanoTime() < deadline) {
            try {
                val response = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/health")).GET().build(),
                    HttpResponse.BodyHandlers.ofString()
                )
                if (response.statusCode() == 200) {
                    return response.body()
                }
            } catch (error: Exception) {
                last = error
                Thread.sleep(250)
            }
        }
        throw last ?: IllegalStateException("health is not ready on $port")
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

    private fun recommendation(): Recommendation {
        return Recommendation(
            sourceEventId = "evt-1",
            correlationId = "run-1",
            instrument = Instrument("SBER"),
            runId = "run-1",
            sequenceNumber = 1,
            signal = Signal.HOLD,
            confidence = 0.0,
            suggestedQuantity = 0,
            dataQuality = "OK",
            reason = "прогрев",
            processingTimeMs = 1,
            metadata = mapOf("targetPosition" to "0"),
            eventId = "stored-id"
        )
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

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
}
