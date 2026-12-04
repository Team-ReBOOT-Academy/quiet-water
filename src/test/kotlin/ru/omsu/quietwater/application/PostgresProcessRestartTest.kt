package ru.omsu.quietwater.application

import com.typesafe.config.ConfigFactory
import ru.omsu.quietwater.adapter.config.EnvConfig
import ru.omsu.quietwater.adapter.persistence.DatabaseRuntime
import ru.omsu.quietwater.adapter.persistence.InMemoryInstrumentWindowStore
import ru.omsu.quietwater.application.candle.ClosedCandleCommand
import ru.omsu.quietwater.application.candle.ProcessClosedCandle
import ru.omsu.quietwater.application.port.outbound.RecommendationPublisher
import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.candle.Instrument
import ru.omsu.quietwater.domain.expert.ExpertReading
import ru.omsu.quietwater.domain.expert.StackParameters
import ru.omsu.quietwater.domain.expert.TradingExpert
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

class PostgresProcessRestartTest {

    @Test
    fun liveProcessRestartsFromPostgreSQL() {
        val container = "qw-pg-${System.currentTimeMillis()}"
        val started = ProcessBuilder(
            "docker", "run", "-d", "--name", container,
            "-e", "POSTGRES_USER=$DB_USER",
            "-e", "POSTGRES_PASSWORD=$DB_PASSWORD",
            "-e", "POSTGRES_DB=$DB_NAME",
            "-p", "127.0.0.1::5432",
            "postgres:17"
        ).redirectErrorStream(true).start()
        val dockerOutput = started.inputStream.readBytes().decodeToString()
        assertEquals(0, started.waitFor(), dockerOutput)
        try {
            val port = hostPort(container)
            val jdbcUrl = "jdbc:postgresql://127.0.0.1:$port/$DB_NAME"
            waitUntilPostgresAccepts(jdbcUrl)
            saveOpenPosition(jdbcUrl)
            val restored = "state.restored candles=10 positions=1"
            repeat(2) {
                val httpPort = freePort()
                val process = launch(jdbcUrl, httpPort)
                try {
                    val output = waitFor(process, restored)
                    val health = httpGet("http://127.0.0.1:$httpPort/health")
                    assertEquals(200, health.statusCode(), output)
                    assertTrue(health.body().contains("database connection is up"), output)
                    assertTrue(output.contains(restored), output)
                } finally {
                    process.destroy()
                    if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                        process.destroyForcibly()
                    }
                }
            }
            assertEquals(10, count(jdbcUrl, "SELECT COUNT(*) FROM stored_candle"))
            assertEquals(1, count(jdbcUrl, "SELECT COUNT(*) FROM strategy_position"))
            assertEquals(10, count(jdbcUrl, "SELECT COUNT(*) FROM recommendation_outbox"))
            replayStoredRecommendation(jdbcUrl)
        } finally {
            ProcessBuilder("docker", "rm", "-f", container).redirectErrorStream(true).start().waitFor()
        }
    }

    private fun saveOpenPosition(jdbcUrl: String) {
        val config = databaseConfig(jdbcUrl, httpPort = freePort())
        val database = DatabaseRuntime(config)
        try {
            assertTrue(database.migrate())
            val state = checkNotNull(database.store)
            val processor = ProcessClosedCandle(
                store = InMemoryInstrumentWindowStore(maxCandlesPerInstrument = 64),
                strategy = strategy(),
                publisher = object : RecommendationPublisher {
                    override fun publish(recommendation: Recommendation): Boolean = true
                },
                runState = state
            )
            OPEN_PATH.take(OPEN_INDEX + 1).forEachIndexed { index, close ->
                processor.handle(command(index, close))
            }
        } finally {
            database.close()
        }
    }

    private fun replayStoredRecommendation(jdbcUrl: String) {
        val database = DatabaseRuntime(databaseConfig(jdbcUrl, httpPort = freePort()))
        try {
            val state = checkNotNull(database.store)
            val stored = checkNotNull(state.findBySource("evt-10"))
            val window = InMemoryInstrumentWindowStore(maxCandlesPerInstrument = 64)
            val trading = strategy()
            val processor = ProcessClosedCandle(
                store = window,
                strategy = trading,
                publisher = object : RecommendationPublisher {
                    override fun publish(recommendation: Recommendation): Boolean = true
                },
                runState = state
            )
            processor.restore(window, trading, state)
            val replay = processor.handle(command(OPEN_INDEX, OPEN_PATH[OPEN_INDEX]))
            assertEquals(stored.eventId, replay.eventId)
            assertEquals(Signal.BUY, replay.signal)
            assertEquals(10, window.window("run-1", Instrument("SBER")).size)
            assertEquals(1, trading.exportPositions().single().lots)
        } finally {
            database.close()
        }
    }

    private fun launch(jdbcUrl: String, httpPort: Int): Process {
        val javaHome = System.getProperty("java.home")
        val java = if (System.getProperty("os.name").startsWith("Windows")) {
            "$javaHome/bin/java.exe"
        } else {
            "$javaHome/bin/java"
        }
        return ProcessBuilder(
            java,
            "-cp",
            System.getProperty("java.class.path"),
            "ru.omsu.quietwater.QuietWaterApplicationKt"
        )
            .directory(Files.createTempDirectory("quiet-water-process").toFile())
            .redirectErrorStream(true)
            .apply {
                environment()["HTTP_HOST"] = "127.0.0.1"
                environment()["HTTP_PORT"] = httpPort.toString()
                environment()["DATABASE_JDBC_URL"] = jdbcUrl
                environment()["DATABASE_USER"] = DB_USER
                environment()["DATABASE_PASSWORD"] = DB_PASSWORD
            }
            .start()
    }

    private fun waitFor(process: Process, marker: String): String {
        val output = StringBuffer()
        val reader = Thread {
            process.inputStream.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    output.append(line).append('\n')
                }
            }
        }
        reader.isDaemon = true
        reader.start()
        val deadline = System.nanoTime() + Duration.ofSeconds(40).toNanos()
        while (System.nanoTime() < deadline) {
            if (output.contains(marker) && output.contains("quiet-water слушает")) {
                return output.toString()
            }
            if (!process.isAlive) {
                reader.join(1_000)
                error(output.toString())
            }
            Thread.sleep(100)
        }
        process.destroyForcibly()
        error(output.toString())
    }

    private fun httpGet(url: String): HttpResponse<String> {
        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
        val request = HttpRequest.newBuilder(URI.create(url)).GET().timeout(Duration.ofSeconds(2)).build()
        val deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos()
        var last: Exception? = null
        while (System.nanoTime() < deadline) {
            try {
                return client.send(request, HttpResponse.BodyHandlers.ofString())
            } catch (error: Exception) {
                last = error
                Thread.sleep(100)
            }
        }
        throw last ?: IllegalStateException(url)
    }

    private fun hostPort(container: String): Int {
        val deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos()
        while (System.nanoTime() < deadline) {
            val probe = ProcessBuilder("docker", "port", container, "5432").redirectErrorStream(true).start()
            val text = probe.inputStream.readBytes().decodeToString().trim()
            probe.waitFor()
            val port = text.lineSequence()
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
                DriverManager.getConnection(jdbcUrl, DB_USER, DB_PASSWORD).use { connection ->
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

    private fun count(jdbcUrl: String, sql: String): Int {
        DriverManager.getConnection(jdbcUrl, DB_USER, DB_PASSWORD).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { rows ->
                    check(rows.next())
                    return rows.getInt(1)
                }
            }
        }
    }

    private fun databaseConfig(jdbcUrl: String, httpPort: Int): EnvConfig {
        return EnvConfig(
            config = ConfigFactory.load().resolve(),
            environment = mapOf(
                "HTTP_PORT" to httpPort.toString(),
                "DATABASE_JDBC_URL" to jdbcUrl,
                "DATABASE_USER" to DB_USER,
                "DATABASE_PASSWORD" to DB_PASSWORD
            )
        )
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun strategy(): StackedIntradayStrategy {
        val signals = List(OPEN_PATH.size) { index ->
            if (index == 1 || index == 4 || index == OPEN_INDEX) Signal.BUY else Signal.HOLD
        }
        return StackedIntradayStrategy(
            parameters = WalkForwardParameters(
                learnSize = 5,
                examSize = 3,
                horizon = 2,
                scoreWindow = 4,
                passThreshold = 0.5,
                rsiPeriod = 3,
                rsiOversold = 30,
                rsiOverbought = 70
            ),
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
            ),
            experts = listOf("rsi", "vwap", "trend", "three-soldiers").map { name ->
                object : TradingExpert {
                    override val name: String = name
                    override val minimumCandles: Int = 1
                    override fun read(series: List<Candle>): ExpertReading {
                        return ExpertReading(name = name, signal = signals[series.lastIndex], ready = true)
                    }
                }
            }
        )
    }

    private fun command(index: Int, close: Double): ClosedCandleCommand {
        return ClosedCandleCommand(
            sourceEventId = "evt-${index + 1}",
            correlationId = "run-1",
            candle = Candle(
                instrument = Instrument("SBER"),
                sequenceNumber = index.toLong() + 1,
                open = close,
                high = close,
                low = close,
                close = close,
                volume = 1.0,
                runId = "run-1",
                tradingDate = "2026-04-01",
                sessionPhase = "MAIN_SESSION"
            )
        )
    }

    companion object {
        const val DB_USER: String = "quiet_water"
        const val DB_PASSWORD: String = "quiet_water"
        const val DB_NAME: String = "quiet_water"
        val OPEN_PATH: List<Double> = listOf(10.0, 10.0, 10.0, 11.0, 11.0, 11.0, 12.0, 12.0, 12.0, 13.0, 13.0, 13.0)
        const val OPEN_INDEX: Int = 9
    }
}
