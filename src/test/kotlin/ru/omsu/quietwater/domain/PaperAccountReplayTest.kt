package ru.omsu.quietwater.domain

import com.typesafe.config.ConfigFactory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import ru.omsu.quietwater.adapter.config.EnvConfig
import ru.omsu.quietwater.adapter.persistence.InMemoryInstrumentWindowStore
import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.candle.Instrument
import ru.omsu.quietwater.domain.expert.IndicatorMath
import ru.omsu.quietwater.domain.signal.Signal
import ru.omsu.quietwater.domain.strategy.StackedIntradayStrategy
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import javax.net.ssl.SSLHandshakeException
import java.util.Locale
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Бумажный счёт на одном лагере и фильтре EMA(200).
 * Лонг только выше средней, шорт только ниже. Окно — сессия и хвост предыдущей.
 * Один случайный старт режется на 1 день, 3 дня (4000 свечей, как прежде), 7 и 30 дней.
 * Боевой стек по-прежнему требует два лагеря.
 */
class PaperAccountReplayTest {

    @Test
    fun paperMoneyFollowsBuyAndSell() {
        val history = loadHistory()
        val config = EnvConfig(ConfigFactory.load(), emptyMap())
        val tail = ConfigFactory.load().getInt("quiet-water.strategy.ema-trend-period")
        assertTrue(history.candles.size >= MIN_CANDLES)
        if (loadNote.isNotEmpty()) {
            println("загрузка: $loadNote")
        }
        println(
            "ряд ${history.ticker}, источник ${history.source}, период ${history.period}, " +
                "свечей ${history.candles.size}, старт ${money(STARTING_CASH)}"
        )
        val earned = HORIZONS.mapNotNull { horizon ->
            if (history.candles.size < horizon.bars) {
                println("${horizon.title}: в ряду ${history.candles.size} свечей, нужно ${horizon.bars}")
                return@mapNotNull null
            }
            val slice = markSessionEnd(history.candles.take(horizon.bars))
            println(
                "окно ${horizon.title}, свечей ${slice.size}, " +
                    "${slice.first().candleTime} .. ${slice.last().candleTime}"
            )
            horizon.title to replay(
                title = "один лагерь, лонг только выше EMA($tail), шорт только ниже, ${horizon.title}",
                ticker = history.ticker,
                candles = slice,
                strategy = config.intradayStrategy(minCamps = 1),
                windowLimit = BARS_PER_SESSION + tail,
                previousTail = tail
            )
        }
        if (earned.isEmpty()) {
            println("ни одно окно не собралось")
            return
        }
        val best = earned.maxOf { (_, value) -> value }
        val winners = earned.filter { (_, value) -> abs(value - best) < 0.01 }
        val names = winners.joinToString(", ") { (title, _) -> title }
        if (winners.size == earned.size && earned.size > 1 && abs(best) < 0.01) {
            println("ничья ${signed(best)}")
        } else if (winners.size > 1) {
            println("ничья $names: ${signed(best)}")
        } else {
            println("больше заработало окно $names: ${signed(best)}")
        }
    }

    private fun replay(
        title: String,
        ticker: String,
        candles: List<Candle>,
        strategy: StackedIntradayStrategy,
        windowLimit: Int,
        previousTail: Int
    ): Double {
        val account = PaperAccount(
            cash = STARTING_CASH,
            budget = TRADE_BUDGET,
            roundTripCost = ConfigFactory.load().getDouble("quiet-water.strategy.round-trip-cost")
        )
        val window = InMemoryInstrumentWindowStore(windowLimit)
        var buys = 0
        var sells = 0
        var sinceReset = 0
        var longPnl = 0.0
        var shortPnl = 0.0
        val reasons = mutableMapOf<String, Int>()
        println(title)
        candles.forEach { candle ->
            sinceReset += 1
            window.append(candle)
            val stored = window.window(RUN_ID, candle.instrument)
            val view = sessionWindow(stored, previousTail)
            assertTrue(view.size <= BARS_PER_SESSION + previousTail, "окно длиннее сессии и хвоста")
            if (sinceReset >= previousTail) {
                assertTrue(view.size >= previousTail, "окно короче EMA")
            }
            val trend = IndicatorMath.ema(view.map { bar -> bar.close }, previousTail).last()
            strategy.blockEntry = { signal ->
                trend == null ||
                    (signal == Signal.BUY && candle.close <= trend) ||
                    (signal == Signal.SELL && candle.close >= trend)
            }
            val decision = strategy.decide(view)
            val lotsBefore = account.lots
            when {
                decision.metadata["positionEffect"] == "CLOSE" -> {
                    val closingLong = lotsBefore > 0
                    val earned = account.close(candle.close)
                    if (closingLong) longPnl += earned else shortPnl += earned
                    val action = if (closingLong) "продажа" else "покупка"
                    println(
                        "$action $ticker ${stamp(candle)} цена ${money(candle.close)} " +
                            "результат сделки ${signed(earned)} остаток ${money(account.cash)}"
                    )
                }
                decision.signal == Signal.BUY && lotsBefore == 0 -> {
                    account.openLong(candle.close)
                    buys += 1
                    println(
                        "покупка $ticker ${stamp(candle)} цена ${money(candle.close)} " +
                            "сумма ${money(TRADE_BUDGET)} остаток ${money(account.cash)}"
                    )
                }
                decision.signal == Signal.SELL && lotsBefore == 0 -> {
                    account.openShort(candle.close)
                    sells += 1
                    println(
                        "продажа $ticker ${stamp(candle)} цена ${money(candle.close)} " +
                            "сумма ${money(TRADE_BUDGET)} остаток ${money(account.cash)}"
                    )
                }
                else -> {
                    assertEquals(Signal.HOLD, decision.signal, decision.reason)
                    reasons[decision.reason] = (reasons[decision.reason] ?: 0) + 1
                }
            }
            assertEquals(account.lots, decision.metadata.getValue("positionLots").toInt(), decision.reason)
            assertTrue(account.cash >= -0.01, "тестовых денег не хватило на ${candle.tradingDate}")
        }
        assertEquals(0, account.lots, "последняя свеча дня должна закрыть позицию")
        assertEquals(buys + sells, account.closedTrades, "каждое открытие должно иметь закрытие")
        assertTrue(account.cash.isFinite())
        assertTrue(abs(account.cash - account.expectedCash()) < 0.05)
        if (buys + sells == 0) {
            val top = reasons.maxByOrNull { (_, count) -> count }
            println("покупок и продаж не было. чаще всего: ${top?.key} (${top?.value ?: 0})")
            strategy.exportJournals().values.forEach { camps ->
                camps.forEach { (camp, rows) ->
                    val mean = if (rows.isEmpty()) 0.0 else rows.average()
                    println("журнал $camp: выходов ${rows.size}, среднее ${money(mean)}")
                }
            }
        }
        val earned = account.cash - STARTING_CASH
        println(
            "заключение: сделок ${account.closedTrades}, заработано ${signed(earned)}, " +
                "лонги ${signed(longPnl)}, шорты ${signed(shortPnl)}, " +
                "было ${money(STARTING_CASH)}, стало ${money(account.cash)}"
        )
        return earned
    }

    private fun sessionWindow(history: List<Candle>, tail: Int): List<Candle> {
        val currentDate = history.last().tradingDate
        val current = history.filter { candle -> candle.tradingDate == currentDate }
        val previous = history.filter { candle -> candle.tradingDate != currentDate }.takeLast(tail)
        return previous + current
    }

    private fun loadHistory(day: LocalDate = randomDay()): History {
        val binance = loadQuietly("binance") { loadBinance(day, spanDays = 30, barLimit = BARS_MONTH) }
        if (binance.size >= MIN_CANDLES) {
            return packed("binance", "BTCUSDT", binance)
        }
        val moex = loadQuietly("moex") { loadMoex(day) }
        if (moex.size >= MIN_CANDLES) {
            return packed("moex", "SBER", moex)
        }
        val archive = loadQuietly("archive") { loadArchive() }
        if (archive.size >= MIN_CANDLES) {
            loadNote += "период $day не скачался, взят сохранённый архив; "
            return packed("archive", "BTCUSDT", archive)
        }
        loadNote += "период $day не скачался, ряд собран на месте; "
        return History(source = "generated", ticker = "SBER", candles = generated(), period = day.toString())
    }

    private fun randomDay(): LocalDate {
        val latest = LocalDate.now(ZoneOffset.UTC).minusDays(31)
        val earliest = LocalDate.of(2018, 1, 1)
        val span = ChronoUnit.DAYS.between(earliest, latest)
        return earliest.plusDays(Random.nextLong(span.coerceAtLeast(1)))
    }

    private fun packed(source: String, ticker: String, candles: List<Candle>): History {
        val period = "${candles.first().candleTime} .. ${candles.last().candleTime}"
        return History(source, ticker, sessions(candles, BARS_PER_SESSION), period)
    }

    private var loadNote: String = ""

    private fun loadQuietly(name: String, loader: () -> List<Candle>): List<Candle> {
        return try {
            val rows = loader()
            if (rows.size < MIN_CANDLES) {
                loadNote += "$name candles=${rows.size}; "
            }
            rows
        } catch (error: Exception) {
            loadNote += "$name: ${shortReason(error)}; "
            emptyList()
        }
    }

    private fun shortReason(error: Throwable): String {
        return when (error) {
            is SSLHandshakeException -> "сертификат отклонён"
            is java.net.http.HttpTimeoutException -> "нет ответа"
            else -> error.javaClass.simpleName
        }
    }

    private fun loadMoex(day: LocalDate): List<Candle> {
        val rows = mutableListOf<List<String>>()
        var columns = emptyList<String>()
        var start = 0
        repeat(6) {
            val till = day.plusDays(3)
            val uri = "https://iss.moex.com/iss/engines/stock/markets/shares/securities/SBER/candles.json" +
                "?interval=10&from=$day&till=$till&iss.meta=off&start=$start"
            val body = http(uri, Duration.ofSeconds(4)) ?: return emptyList()
            val page = parseMoex(body)
            if (columns.isEmpty()) {
                columns = page.first
            }
            if (page.second.isEmpty()) {
                return rows.mapIndexed { index, values -> moexCandle(columns, values, index) }
            }
            rows += page.second
            start += page.second.size
        }
        return rows.mapIndexed { index, values -> moexCandle(columns, values, index) }
    }

    private fun parseMoex(body: String): Pair<List<String>, List<List<String>>> {
        val candles = Json.parseToJsonElement(body).jsonObject.getValue("candles").jsonObject
        val columns = candles.getValue("columns").jsonArray.map { cell -> cell.jsonPrimitive.content }
        val data = candles.getValue("data").jsonArray.map { row ->
            row.jsonArray.map { cell -> cell.jsonPrimitive.content }
        }
        return columns to data
    }

    private fun moexCandle(columns: List<String>, values: List<String>, index: Int): Candle {
        fun field(name: String): String = values[columns.indexOf(name)]
        val begin = field("begin")
        return Candle(
            instrument = Instrument("SBER"),
            sequenceNumber = index.toLong() + 1,
            open = field("open").toDouble(),
            high = field("high").toDouble(),
            low = field("low").toDouble(),
            close = field("close").toDouble(),
            volume = field("volume").toDouble(),
            runId = RUN_ID,
            candleTime = begin,
            tradingDate = begin.take(10),
            sessionPhase = "MAIN_SESSION",
            timeframe = "10m"
        )
    }

    private fun loadArchive(): List<Candle> {
        val stream = javaClass.classLoader.getResourceAsStream("candles/btcusdt-1m.json") ?: return emptyList()
        return stream.bufferedReader().use { reader -> parseKlines(reader.readText()) }
    }

    private fun loadBinance(day: LocalDate, spanDays: Int, barLimit: Int): List<Candle> {
        val rows = mutableListOf<List<String>>()
        var cursor = day.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
        val end = day.plusDays(spanDays.toLong()).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
        var host = BINANCE_HOSTS.first()
        while (rows.size < barLimit && cursor < end) {
            val page = binancePage(host, cursor, end) ?: return parseRows(rows)
            if (page.second.isEmpty()) {
                return parseRows(rows)
            }
            host = page.first
            val room = barLimit - rows.size
            rows += page.second.take(room)
            val next = page.second.last().first().toLong() + 60_000
            if (next <= cursor) {
                return parseRows(rows)
            }
            cursor = next
        }
        return parseRows(rows)
    }

    private fun binancePage(preferred: String, start: Long, end: Long): Pair<String, List<List<String>>>? {
        val query = "symbol=BTCUSDT&interval=1m&limit=1000&startTime=$start&endTime=$end"
        val hosts = listOf(preferred) + BINANCE_HOSTS.filter { it != preferred }
        for (host in hosts) {
            val body = http("$host/api/v3/klines?$query", Duration.ofSeconds(20), note = false) ?: continue
            val page = Json.parseToJsonElement(body).jsonArray.map { row ->
                row.jsonArray.map { cell -> cell.jsonPrimitive.content }
            }
            if (page.isNotEmpty()) {
                return host to page
            }
            return host to emptyList()
        }
        loadNote += "binance: нет ответа; "
        return null
    }

    private fun parseKlines(body: String): List<Candle> {
        val rows = Json.parseToJsonElement(body).jsonArray.map { row ->
            row.jsonArray.map { cell -> cell.jsonPrimitive.content }
        }
        return parseRows(rows)
    }

    private fun parseRows(rows: List<List<String>>): List<Candle> {
        return rows.mapIndexed { index, values -> binanceCandle(values, index) }
    }

    private fun binanceCandle(values: List<String>, index: Int): Candle {
        val opened = Instant.ofEpochMilli(values[0].toLong()).atOffset(ZoneOffset.UTC)
        val open = values[1].toDouble()
        val high = values[2].toDouble()
        val low = values[3].toDouble()
        val close = values[4].toDouble()
        return Candle(
            instrument = Instrument("BTCUSDT"),
            sequenceNumber = index.toLong() + 1,
            open = open,
            high = maxOf(high, low, open, close),
            low = minOf(low, high, open, close),
            close = close,
            volume = values[5].toDouble(),
            runId = RUN_ID,
            candleTime = opened.toString(),
            tradingDate = opened.toLocalDate().toString(),
            sessionPhase = "MAIN_SESSION",
            timeframe = "1m"
        )
    }

    private fun http(uri: String, timeout: Duration, note: Boolean = true): String? {
        val request = HttpRequest.newBuilder(URI.create(uri))
            .timeout(timeout)
            .header("User-Agent", "quiet-water-paper-test")
            .GET()
            .build()
        return try {
            val response = client.send(request, HttpResponse.BodyHandlers.ofString(java.nio.charset.StandardCharsets.UTF_8))
            if (response.statusCode() == 200) {
                response.body()
            } else {
                if (note) {
                    loadNote += "http ${response.statusCode()}; "
                }
                null
            }
        } catch (error: Exception) {
            if (note) {
                loadNote += "${shortReason(error)}; "
            }
            null
        }
    }

    private fun generated(): List<Candle> {
        val random = Random(7)
        var price = 280.0
        val rows = mutableListOf<Candle>()
        repeat(DAYS) { day ->
            val date = "2024-09-${(2 + day).toString().padStart(2, '0')}"
            repeat(BARS_PER_DAY) { bar ->
                val drift = if (day < DAYS / 2) 0.35 else -0.28
                val open = price
                val close = (price + drift + random.nextDouble(-0.8, 0.8)).coerceAtLeast(50.0)
                price = close
                rows += Candle(
                    instrument = Instrument("SBER"),
                    sequenceNumber = rows.size.toLong() + 1,
                    open = open,
                    high = maxOf(open, close) + random.nextDouble(0.05, 0.4),
                    low = minOf(open, close) - random.nextDouble(0.05, 0.4),
                    close = close,
                    volume = 10_000.0 + random.nextInt(5_000),
                    runId = RUN_ID,
                    candleTime = "$date ${10 + bar / 6}:${(bar % 6) * 10}",
                    tradingDate = date,
                    sessionPhase = "MAIN_SESSION",
                    timeframe = "10m"
                )
            }
        }
        return rows
    }

    /**
     * Минутный архив режется на сессии той же длины, что и торговый день стенда.
     * Журнал лагерей копится между сессиями, а позиция по-прежнему не переносится на следующий день.
     */
    private fun sessions(candles: List<Candle>, barsPerSession: Int): List<Candle> {
        val start = LocalDate.parse(candles.first().tradingDate ?: candles.first().candleTime.orEmpty().take(10))
        return candles.mapIndexed { index, candle ->
            candle.copy(tradingDate = start.plusDays((index / barsPerSession).toLong()).toString())
        }
    }

    private fun markSessionEnd(candles: List<Candle>): List<Candle> {
        return candles.mapIndexed { index, candle ->
            val lastOfDay = index == candles.lastIndex || candles[index + 1].tradingDate != candle.tradingDate
            if (lastOfDay) candle.copy(sessionPhase = "FLATTEN") else candle
        }
    }

    private class PaperAccount(
        var cash: Double,
        private val budget: Double,
        private val roundTripCost: Double
    ) {
        var lots: Int = 0
            private set
        var closedTrades: Int = 0
            private set
        private var units: Double = 0.0
        private var entry: Double = 0.0
        private var realized: Double = 0.0

        fun openLong(price: Double) {
            val spend = minOf(budget, cash)
            units = spend / price
            cash -= spend
            lots = 1
            entry = price
        }

        fun openShort(price: Double) {
            units = budget / price
            cash += budget
            lots = -1
            entry = price
        }

        fun close(price: Double): Double {
            val commission = roundTripCost * entry * units
            val pnl = if (lots > 0) {
                cash += units * price
                (price - entry) * units - commission
            } else {
                cash -= units * price
                (entry - price) * units - commission
            }
            cash -= commission
            realized += pnl
            lots = 0
            units = 0.0
            closedTrades += 1
            return pnl
        }

        fun expectedCash(): Double = STARTING_CASH + realized
    }

    private data class Horizon(
        val title: String,
        val bars: Int
    )

    private data class History(
        val source: String,
        val ticker: String,
        val candles: List<Candle>,
        val period: String
    )

    companion object {
        const val RUN_ID: String = "paper-replay"
        val BINANCE_HOSTS: List<String> = listOf(
            "https://api.binance.com",
            "https://data-api.binance.vision"
        )
        const val STARTING_CASH: Double = 100_000.0
        const val TRADE_BUDGET: Double = 10_000.0
        const val MIN_CANDLES: Int = 80
        const val DAYS: Int = 12
        const val BARS_PER_DAY: Int = 36
        const val BARS_PER_SESSION: Int = 300
        const val BARS_ONE_DAY: Int = 1_440
        const val BARS_THREE_DAYS: Int = 4_000
        const val BARS_WEEK: Int = 7 * BARS_ONE_DAY
        const val BARS_MONTH: Int = 30 * BARS_ONE_DAY
        private val HORIZONS: List<Horizon> = listOf(
            Horizon("1 день", BARS_ONE_DAY),
            Horizon("3 дня", BARS_THREE_DAYS),
            Horizon("7 дней", BARS_WEEK),
            Horizon("30 дней", BARS_MONTH)
        )

        private val client: HttpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build()

        private fun money(value: Double): String = String.format(Locale.US, "%.2f", value)

        private fun signed(value: Double): String {
            return if (value >= 0.0) "+${money(value)}" else money(value)
        }

        private fun stamp(candle: Candle): String {
            return listOfNotNull(candle.tradingDate, candle.candleTime).joinToString(" ")
        }
    }
}
