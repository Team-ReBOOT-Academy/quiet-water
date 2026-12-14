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
import ru.omsu.quietwater.domain.expert.BollingerSqueezeExpert
import ru.omsu.quietwater.domain.expert.CandlestickExpert
import ru.omsu.quietwater.domain.expert.ExpertReading
import ru.omsu.quietwater.domain.expert.HigherTimeframeExpert
import ru.omsu.quietwater.domain.expert.IndicatorMath
import ru.omsu.quietwater.domain.expert.LiquidityExpert
import ru.omsu.quietwater.domain.expert.ModelStack
import ru.omsu.quietwater.domain.expert.RangeBreakExpert
import ru.omsu.quietwater.domain.expert.RsiExpert
import ru.omsu.quietwater.domain.expert.StackParameters
import ru.omsu.quietwater.domain.expert.ThreeSoldiersExpert
import ru.omsu.quietwater.domain.expert.TradingExpert
import ru.omsu.quietwater.domain.expert.TrendExpert
import ru.omsu.quietwater.domain.expert.VwapExpert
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
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Бумажный счёт на одном лагере и фильтре EMA(200).
 * Лонг только выше средней, шорт только ниже. Окно — сессия и хвост предыдущей.
 * Один случайный старт режется на 1 день, 3 дня (4000 свечей, как прежде), 7 и 30 дней.
 * Боевой стек открывает сделку от одного лагеря и EMA(200), журнал с 4 выходов.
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
            ).earned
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

    @Test
    fun vwapReversionStochOnThePinnedSeries() {
        val day = LocalDate.parse(PINNED_START)
        val rows = loadBinance(day, spanDays = 3, barLimit = BARS_THREE_DAYS)
        assertEquals(BARS_THREE_DAYS, rows.size, "ряд $PINNED_START не собрался, свечей ${rows.size}. $loadNote")
        val candles = markSessionEnd(sessions(rows, BARS_PER_SESSION))
        assertTrue(candles.first().candleTime.orEmpty().startsWith(PINNED_START))
        val cost = ConfigFactory.load().getDouble("quiet-water.strategy.round-trip-cost")
        println(
            "vwap-reversion-stoch на том же ряде: VWAP сессии без текущей свечи, " +
                "медленный %K(14,3) ниже 20 или выше 80, две свечи подряд в сторону входа, " +
                "выход у VWAP без переворота, пауза $PAUSE_BARS, ставка ${money(TRADE_BUDGET)}"
        )
        replayVwapStoch(candles, cost)
    }

    @Test
    fun everyPastRuleOnOneRandomStart() {
        val history = loadHistory()
        val config = EnvConfig(ConfigFactory.load(), emptyMap())
        val tail = ConfigFactory.load().getInt("quiet-water.strategy.ema-trend-period")
        val cost = ConfigFactory.load().getDouble("quiet-water.strategy.round-trip-cost")
        val horizonBars = config.walkForwardParameters.horizon
        val experts = paperExperts(config)
        val fastEma = ConfigFactory.load().getInt("quiet-water.strategy.ema-fast-period")
        assertTrue(history.candles.size >= MIN_CANDLES)
        if (loadNote.isNotEmpty()) {
            println("загрузка: $loadNote")
        }
        println(
            "ряд ${history.ticker}, источник ${history.source}, период ${history.period}, " +
                "свечей ${history.candles.size}"
        )
        val works = mutableListOf<Work>()
        HORIZONS.forEach { horizon ->
            if (history.candles.size < horizon.bars) {
                println("${horizon.title}: в ряду ${history.candles.size} свечей, нужно ${horizon.bars}")
                return@forEach
            }
            val slice = markSessionEnd(history.candles.take(horizon.bars))
            println(
                "окно ${horizon.title}, свечей ${slice.size}, " +
                    "${slice.first().candleTime} .. ${slice.last().candleTime}"
            )
            works += worksFor(
                horizon = horizon.title,
                candles = slice,
                ticker = history.ticker,
                config = config,
                tail = tail,
                cost = cost,
                holdBars = horizonBars,
                fastEma = fastEma,
                experts = experts
            )
        }
        val threads = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        println("прогонов ${works.size}, потоков $threads")
        System.out.flush()
        val pool = Executors.newFixedThreadPool(threads)
        val gate = Any()
        try {
            val futures = works.map { work ->
                pool.submit(Callable {
                    val score = work.run()
                    synchronized(gate) {
                        println(
                            "${work.horizon} | ${score.title} | сделок ${score.trades} | " +
                                "${signed(score.earned)} | лонги ${signed(score.longs)} | шорты ${signed(score.shorts)}"
                        )
                        System.out.flush()
                    }
                    work.horizon to score
                })
            }
            val finished = futures.map { future -> future.get() }
            HORIZONS.forEach { horizon ->
                val scores = finished.filter { (name, _) -> name == horizon.title }.map { (_, score) -> score }
                if (scores.isEmpty()) {
                    return@forEach
                }
                val best = scores.maxOf { score -> score.earned }
                val winners = scores.filter { score -> abs(score.earned - best) < 0.01 }
                println(
                    "на окне ${horizon.title} больше: " +
                        winners.joinToString(", ") { score -> "${score.title} ${signed(score.earned)}" }
                )
            }
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun tenRandomWindows() {
        val config = EnvConfig(ConfigFactory.load(), emptyMap())
        val tail = ConfigFactory.load().getInt("quiet-water.strategy.ema-trend-period")
        val cost = ConfigFactory.load().getDouble("quiet-water.strategy.round-trip-cost")
        val horizonBars = config.walkForwardParameters.horizon
        val fastEma = ConfigFactory.load().getInt("quiet-water.strategy.ema-fast-period")
        val tableRows = listOf(
            "мой: один лагерь + EMA(200)",
            "возврат к VWAP со стохастиком",
            "пауза 20 свечей после убыточного шорта",
            "сброс после прибыльного лонга",
            "один лагерь без фильтра",
            "два лагеря",
            "сжатие Боллинджера",
            "пол сессии: VWAP и EMA($fastEma)"
        )
        val threads = RANDOM_WINDOWS.coerceAtMost(Runtime.getRuntime().availableProcessors().coerceAtLeast(2))
        println("10 месяцев сразу, по одному потоку на месяц. Потоков $threads.")
        val histories = mutableListOf<History>()
        val used = mutableSetOf<LocalDate>()
        var attempts = 0
        while (histories.size < RANDOM_WINDOWS && attempts < RANDOM_WINDOWS * 3) {
            attempts += 1
            val day = randomDay()
            if (!used.add(day)) {
                continue
            }
            val rows = loadBinance(day, spanDays = 30, barLimit = BARS_MONTH)
            if (rows.size < BARS_MONTH) {
                println("$day не собрался, свечей ${rows.size}")
                continue
            }
            val history = packed("binance", "BTCUSDT", rows)
            histories += history
            println("ряд ${histories.size}: ${history.period}, свечей ${history.candles.size}")
            System.out.flush()
        }
        assertEquals(RANDOM_WINDOWS, histories.size, "собралось рядов ${histories.size} из $attempts попыток. $loadNote")
        val pool = Executors.newFixedThreadPool(threads)
        val gate = Any()
        try {
            val futures = histories.mapIndexed { index, history ->
                pool.submit(Callable {
                    val series = "ряд ${index + 1} ${history.period}"
                    val scores = HORIZONS.flatMap { horizon ->
                        val slice = markSessionEnd(history.candles.take(horizon.bars))
                        worksFor(
                            horizon = horizon.title,
                            candles = slice,
                            ticker = history.ticker,
                            config = config,
                            tail = tail,
                            cost = cost,
                            holdBars = horizonBars,
                            fastEma = fastEma,
                            experts = paperExperts(config),
                            titles = tableRows.toSet()
                        ).map { work ->
                            val score = work.run()
                            Triple(horizon.title, score.title, score)
                        }
                    }
                    synchronized(gate) {
                        println("ряд ${index + 1} посчитан, ${history.period}")
                        System.out.flush()
                    }
                    series to scores
                })
            }
            val finished = futures.map { future -> future.get() }
            finished.forEach { (series, scores) ->
                println()
                println(series)
                println("Правило | 1 день | 3 дня | 7 дней | 30 дней")
                tableRows.forEach { title ->
                    val cells = HORIZONS.joinToString(" | ") { horizon ->
                        val earned = scores.find { (window, row, _) -> window == horizon.title && row == title }?.third?.earned
                        if (earned == null) "—" else signed(earned)
                    }
                    println("$title | $cells")
                }
                val month = scores.filter { (window, _, _) -> window == "30 дней" }
                val best = month.maxOf { (_, _, score) -> score.earned }
                val winners = month.filter { (_, _, score) -> abs(score.earned - best) < 0.01 }
                println(
                    "на 30 днях больше: " +
                        winners.joinToString(", ") { (_, _, score) -> "${score.title} ${signed(score.earned)}" }
                )
            }
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun guardedCampOnKnownMonths() {
        val config = EnvConfig(ConfigFactory.load(), emptyMap())
        val loaded = ConfigFactory.load()
        val tail = loaded.getInt("quiet-water.strategy.ema-trend-period")
        val holdBars = config.walkForwardParameters.horizon
        val fastPeriod = loaded.getInt("quiet-water.strategy.ema-fast-period")
        val minResolved = loaded.getInt("quiet-water.strategy.min-resolved")
        val variants = listOf(
            "мой: один лагерь + EMA(200)" to EntryGate(),
            "комиссия и шорт по журналу" to EntryGate(
                fee = true,
                shortJournal = true,
                holdBars = holdBars,
                fastPeriod = fastPeriod,
                minResolved = minResolved
            ),
            "регрессия на $holdBars свечей" to EntryGate(
                regression = true,
                holdBars = holdBars,
                fastPeriod = fastPeriod,
                minResolved = minResolved
            ),
            "комиссия, шорт и регрессия" to EntryGate(
                fee = true,
                shortJournal = true,
                regression = true,
                holdBars = holdBars,
                fastPeriod = fastPeriod,
                minResolved = minResolved
            )
        )
        val threads = KNOWN_MONTHS.size.coerceAtMost(Runtime.getRuntime().availableProcessors().coerceAtLeast(2))
        println("те же 10 месяцев. Проверки входа и регрессия, потоков $threads.")
        val histories = KNOWN_MONTHS.map { day ->
            val rows = loadBinance(day, spanDays = 30, barLimit = BARS_MONTH)
            assertTrue(rows.size >= BARS_MONTH, "$day не собрался, свечей ${rows.size}. $loadNote")
            val history = packed("binance", "BTCUSDT", rows)
            println("${history.period}, свечей ${history.candles.size}")
            System.out.flush()
            history
        }
        val pool = Executors.newFixedThreadPool(threads)
        val gateLock = Any()
        try {
            val futures = histories.map { history ->
                pool.submit(Callable {
                    val scores = HORIZONS.flatMap { horizon ->
                        val slice = markSessionEnd(history.candles.take(horizon.bars))
                        variants.map { (title, entryGate) ->
                            val score = replay(
                                title = title,
                                ticker = history.ticker,
                                candles = slice,
                                strategy = config.intradayStrategy(minCamps = 1),
                                windowLimit = BARS_PER_SESSION + tail,
                                previousTail = tail,
                                verbose = false,
                                useEmaFilter = true,
                                gate = entryGate
                            )
                            Triple(horizon.title, title, score)
                        }
                    }
                    synchronized(gateLock) {
                        println("посчитан ${history.period}")
                        System.out.flush()
                    }
                    history.period to scores
                })
            }
            val finished = futures.map { future -> future.get() }
            val totals = linkedMapOf<String, Double>()
            variants.forEach { (title, _) -> totals[title] = 0.0 }
            finished.forEach { (period, scores) ->
                println()
                println(period)
                println("Правило | 1 день | 3 дня | 7 дней | 30 дней")
                variants.forEach { (title, _) ->
                    val cells = HORIZONS.joinToString(" | ") { horizon ->
                        val earned = scores.find { (window, row, _) ->
                            window == horizon.title && row == title
                        }?.third?.earned
                        if (earned == null) "—" else signed(earned)
                    }
                    val month = scores.find { (window, row, _) -> window == "30 дней" && row == title }?.third?.earned
                    if (month != null) {
                        totals[title] = totals.getValue(title) + month
                    }
                    println("$title | $cells")
                }
            }
            println()
            println("сумма 30 дней")
            totals.forEach { (title, earned) -> println("$title | ${signed(earned)}") }
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun oneLongPerDayOnKnownMonths() {
        val config = EnvConfig(ConfigFactory.load(), emptyMap())
        val tail = ConfigFactory.load().getInt("quiet-water.strategy.ema-trend-period")
        val variants = listOf(
            "один лонг в день" to EntryGate(longOnly = true, onePerDay = true),
            "один лонг в день, тейк от двух комиссий" to EntryGate(
                longOnly = true,
                onePerDay = true,
                targetMultiple = 2.0
            )
        )
        val threads = KNOWN_MONTHS.size.coerceAtMost(Runtime.getRuntime().availableProcessors().coerceAtLeast(2))
        println("один лонг в день, журнал с 4 выходов, 30 дней, потоков $threads.")
        val histories = KNOWN_MONTHS.map { day ->
            val rows = loadBinance(day, spanDays = 30, barLimit = BARS_MONTH)
            assertTrue(rows.size >= BARS_MONTH, "$day не собрался, свечей ${rows.size}. $loadNote")
            val history = packed("binance", "BTCUSDT", rows)
            println("${history.period}, свечей ${history.candles.size}")
            System.out.flush()
            history
        }
        val pool = Executors.newFixedThreadPool(threads)
        val gateLock = Any()
        try {
            val futures = histories.map { history ->
                pool.submit(Callable {
                    val slice = markSessionEnd(history.candles.take(BARS_MONTH))
                    val scores = variants.map { (title, entryGate) ->
                        title to replay(
                            title = title,
                            ticker = history.ticker,
                            candles = slice,
                            strategy = config.intradayStrategy(minCamps = 1, minResolved = 4),
                            windowLimit = BARS_PER_SESSION + tail,
                            previousTail = tail,
                            verbose = false,
                            useEmaFilter = true,
                            gate = entryGate
                        )
                    }
                    synchronized(gateLock) {
                        println("посчитан ${history.period}")
                        System.out.flush()
                    }
                    history.period to scores
                })
            }
            val finished = futures.map { future -> future.get() }
            val totals = linkedMapOf<String, Double>()
            val monthsWithTrades = linkedMapOf<String, Int>()
            variants.forEach { (title, _) ->
                totals[title] = 0.0
                monthsWithTrades[title] = 0
            }
            println()
            println("Месяц | правило | результат | сделки | лонги | шорты")
            finished.forEach { (period, scores) ->
                scores.forEach { (title, score) ->
                    totals[title] = totals.getValue(title) + score.earned
                    if (score.trades > 0) {
                        monthsWithTrades[title] = monthsWithTrades.getValue(title) + 1
                    }
                    println(
                        "$period | $title | ${signed(score.earned)} | ${score.trades} | " +
                            "${signed(score.longs)} | ${signed(score.shorts)}"
                    )
                }
            }
            println()
            variants.forEach { (title, _) ->
                println(
                    "$title | сумма ${signed(totals.getValue(title))} | " +
                        "месяцев со сделками ${monthsWithTrades.getValue(title)} из ${finished.size}"
                )
            }
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun serviceRuleOnAiMonths() {
        val config = EnvConfig(ConfigFactory.load(), emptyMap())
        val months = listOf(
            "2024-12", "2025-01", "2025-02", "2025-03",
            "2025-04", "2025-05", "2025-06", "2025-07"
        )
        val loaded = months.map { month ->
            val candles = markSessionEnd(loadLocalMinuteZip(month))
            assertTrue(candles.size >= 20_000, "$month свечей ${candles.size}")
            println("$month свечей ${candles.size}")
            System.out.flush()
            month to candles
        }
        val threads = loaded.size.coerceAtMost(Runtime.getRuntime().availableProcessors().coerceAtLeast(2))
        println("один лагерь, журнал с 4, EMA(200), окно как у сервиса, потоков $threads")
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val futures = loaded.map { (month, candles) ->
                pool.submit(Callable {
                    val strategy = config.intradayStrategy(minCamps = 1, minResolved = 4, trendFilter = true)
                    val score = replay(
                        title = month,
                        ticker = "BTCUSDT",
                        candles = candles,
                        strategy = strategy,
                        windowLimit = strategy.historyLimit,
                        previousTail = BARS_ONE_DAY,
                        verbose = false,
                        useEmaFilter = false
                    )
                    synchronized(loaded) {
                        println("посчитан $month ${signed(score.earned)} сделок ${score.trades}")
                        System.out.flush()
                    }
                    month to score
                })
            }
            val finished = futures.map { future -> future.get() }
            var sum = 0.0
            var traded = 0
            println()
            println("Месяц | результат | сделки | лонги | шорты")
            finished.forEach { (month, score) ->
                sum += score.earned
                if (score.trades > 0) {
                    traded += 1
                }
                println(
                    "$month | ${signed(score.earned)} | ${score.trades} | " +
                        "${signed(score.longs)} | ${signed(score.shorts)}"
                )
            }
            println("сумма ${signed(sum)} | месяцев со сделками $traded из ${finished.size}")
        } finally {
            pool.shutdown()
        }
    }

    private fun loadLocalMinuteZip(month: String): List<Candle> {
        val file = java.io.File(System.getenv("TEMP"), "BTCUSDT-1m-$month.zip")
        assertTrue(file.isFile && file.length() > 100_000, "$month нет файла ${file.path}")
        val rows = mutableListOf<Candle>()
        java.util.zip.ZipInputStream(file.inputStream()).use { zip ->
            check(zip.nextEntry != null) { "$month пустой архив" }
            zip.bufferedReader().lineSequence().forEach { line ->
                if (line.isEmpty() || !line[0].isDigit()) {
                    return@forEach
                }
                val col = line.split(',')
                val raw = col[0].toDouble()
                val millis = if (raw > 100_000_000_000_000.0) (raw / 1000.0).toLong() else raw.toLong()
                val opened = Instant.ofEpochMilli(millis).atOffset(ZoneOffset.UTC)
                val open = col[1].toDouble()
                val high = col[2].toDouble()
                val low = col[3].toDouble()
                val close = col[4].toDouble()
                rows += Candle(
                    instrument = Instrument("BTCUSDT"),
                    sequenceNumber = rows.size.toLong() + 1,
                    open = open,
                    high = maxOf(high, low, open, close),
                    low = minOf(low, high, open, close),
                    close = close,
                    volume = col[5].toDouble(),
                    runId = RUN_ID,
                    candleTime = opened.toString(),
                    tradingDate = opened.toLocalDate().toString(),
                    sessionPhase = "MAIN_SESSION",
                    timeframe = "1m"
                )
            }
        }
        return rows
    }

    private fun replay(
        title: String,
        ticker: String,
        candles: List<Candle>,
        strategy: StackedIntradayStrategy,
        windowLimit: Int,
        previousTail: Int,
        verbose: Boolean = true,
        useEmaFilter: Boolean = true,
        resetAfterWinningLong: Boolean = false,
        resetJournalEachSession: Boolean = false,
        onClosed: (Boolean, Double, Candle) -> Unit = { _, _, _ -> },
        denyEntry: (Signal, Candle, List<Candle>) -> Boolean = { _, _, _ -> false },
        gate: EntryGate = EntryGate()
    ): Score {
        val roundTripCost = ConfigFactory.load().getDouble("quiet-water.strategy.round-trip-cost")
        val account = PaperAccount(
            cash = STARTING_CASH,
            budget = TRADE_BUDGET,
            roundTripCost = roundTripCost
        )
        val model = if (gate.regression) {
            ForwardReturnModel(
                horizon = gate.holdBars,
                slowPeriod = previousTail,
                fastPeriod = gate.fastPeriod,
                cost = roundTripCost
            )
        } else {
            null
        }
        val closes = if (model == null) emptyList() else candles.map { bar -> bar.close }
        val window = InMemoryInstrumentWindowStore(windowLimit)
        var buys = 0
        var sells = 0
        var sinceReset = 0
        var longPnl = 0.0
        var shortPnl = 0.0
        val reasons = mutableMapOf<String, Int>()
        var sessionDate = ""
        var openedDay = ""
        if (verbose) {
            println(title)
        }
        candles.forEachIndexed { index, candle ->
            if (resetJournalEachSession && candle.tradingDate != sessionDate) {
                if (sessionDate.isNotEmpty()) {
                    strategy.restore(emptyList(), emptyMap(), emptyMap())
                }
                sessionDate = candle.tradingDate.orEmpty()
            }
            sinceReset += 1
            window.append(candle)
            val stored = window.window(RUN_ID, candle.instrument)
            val view = sessionWindow(stored, previousTail)
            assertTrue(view.size <= BARS_PER_SESSION + previousTail, "окно длиннее сессии и хвоста")
            if (useEmaFilter && sinceReset >= previousTail) {
                assertTrue(view.size >= previousTail, "окно короче EMA")
            }
            val trend = IndicatorMath.ema(view.map { bar -> bar.close }, previousTail).last()
            strategy.blockEntry = { signal ->
                val emaBlocks = useEmaFilter && (
                    trend == null ||
                        (signal == Signal.BUY && candle.close <= trend) ||
                        (signal == Signal.SELL && candle.close >= trend)
                    )
                val feeBlocks = gate.fee && feeTooSmall(signal, candle.close, trend, strategy.offeredTarget, roundTripCost)
                val shortBlocks = gate.shortJournal && signal == Signal.SELL &&
                    !shortSideClear(strategy, candle, gate.minResolved)
                val regressionBlocks = model?.blocks(signal, closes, index) == true
                val longBlocks = gate.longOnly && signal == Signal.SELL
                val dayBlocks = gate.onePerDay && dayKey(candle) == openedDay
                val targetBlocks = gate.targetMultiple > 0.0 &&
                    targetTooClose(signal, candle.close, strategy.offeredTarget, roundTripCost, gate.targetMultiple)
                emaBlocks || feeBlocks || shortBlocks || regressionBlocks ||
                    longBlocks || dayBlocks || targetBlocks || denyEntry(signal, candle, view)
            }
            val decision = strategy.decide(view)
            val lotsBefore = account.lots
            when {
                decision.metadata["positionEffect"] == "CLOSE" -> {
                    val closingLong = lotsBefore > 0
                    val earned = account.close(candle.close)
                    if (closingLong) longPnl += earned else shortPnl += earned
                    onClosed(closingLong, earned, candle)
                    if (resetAfterWinningLong && closingLong && earned > 0.0) {
                        window.replace(candle.runId, candle.instrument, emptyList())
                        strategy.restore(emptyList(), emptyMap(), emptyMap())
                        sinceReset = 0
                    }
                    if (verbose) {
                        val action = if (closingLong) "продажа" else "покупка"
                        println(
                            "$action $ticker ${stamp(candle)} цена ${money(candle.close)} " +
                                "результат сделки ${signed(earned)} остаток ${money(account.cash)}"
                        )
                    }
                }
                decision.signal == Signal.BUY && lotsBefore == 0 -> {
                    openedDay = dayKey(candle)
                    account.openLong(candle.close)
                    buys += 1
                    if (verbose) {
                        println(
                            "покупка $ticker ${stamp(candle)} цена ${money(candle.close)} " +
                                "сумма ${money(TRADE_BUDGET)} остаток ${money(account.cash)}"
                        )
                    }
                }
                decision.signal == Signal.SELL && lotsBefore == 0 -> {
                    openedDay = dayKey(candle)
                    account.openShort(candle.close)
                    sells += 1
                    if (verbose) {
                        println(
                            "продажа $ticker ${stamp(candle)} цена ${money(candle.close)} " +
                                "сумма ${money(TRADE_BUDGET)} остаток ${money(account.cash)}"
                        )
                    }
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
        if (verbose && buys + sells == 0) {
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
        if (verbose) {
            println(
                "заключение: сделок ${account.closedTrades}, заработано ${signed(earned)}, " +
                    "лонги ${signed(longPnl)}, шорты ${signed(shortPnl)}, " +
                    "было ${money(STARTING_CASH)}, стало ${money(account.cash)}"
            )
        }
        return Score(title, account.closedTrades, earned, longPnl, shortPnl)
    }

    private fun replayVwapStoch(candles: List<Candle>, roundTripCost: Double, verbose: Boolean = true): Score {
        val account = PaperAccount(cash = STARTING_CASH, budget = TRADE_BUDGET, roundTripCost = roundTripCost)
        var pause = 0
        var entry = 0.0
        var units = 0.0
        var longPnl = 0.0
        var shortPnl = 0.0
        var pricePnl = 0.0
        var commission = 0.0
        var atVwap = 0
        var atFlatten = 0
        candles.forEachIndexed { index, candle ->
            val session = candles.subList(0, index + 1).takeLastWhile { bar -> bar.tradingDate == candle.tradingDate }
            val vwap = sessionVwap(session.dropLast(1))
            val stochastic = slowStochastic(candles.subList(0, index + 1))
            val flatten = candle.sessionPhase == "FLATTEN"
            val lotsBefore = account.lots
            val backToVwap = vwap != null && (
                (lotsBefore > 0 && candle.close >= vwap) || (lotsBefore < 0 && candle.close <= vwap)
                )
            if (lotsBefore != 0 && (flatten || backToVwap)) {
                val earned = account.close(candle.close)
                val round = if (lotsBefore > 0) (candle.close - entry) * units else (entry - candle.close) * units
                val fee = roundTripCost * entry * units
                pricePnl += round
                commission += fee
                if (lotsBefore > 0) longPnl += earned else shortPnl += earned
                if (backToVwap && !flatten) atVwap += 1 else atFlatten += 1
                pause = PAUSE_BARS
                if (verbose) {
                    val action = if (lotsBefore > 0) "продажа" else "покупка"
                    println(
                        "$action BTCUSDT ${stamp(candle)} цена ${money(candle.close)} " +
                            "результат сделки ${signed(earned)} остаток ${money(account.cash)}"
                    )
                }
            } else if (lotsBefore == 0 && pause > 0) {
                pause -= 1
            } else if (lotsBefore == 0 && !flatten && vwap != null && stochastic != null) {
                val gap = abs(vwap - candle.close) / candle.close
                val side = when {
                    gap <= roundTripCost -> Signal.HOLD
                    candle.close < vwap && stochastic <= STOCH_OVERSOLD && twoCandles(candles, index, down = true) -> Signal.BUY
                    candle.close > vwap && stochastic >= STOCH_OVERBOUGHT && twoCandles(candles, index, down = false) -> Signal.SELL
                    else -> Signal.HOLD
                }
                if (side == Signal.BUY) {
                    val spend = minOf(TRADE_BUDGET, account.cash)
                    units = spend / candle.close
                    entry = candle.close
                    account.openLong(candle.close)
                    if (verbose) {
                        println(
                            "покупка BTCUSDT ${stamp(candle)} цена ${money(candle.close)} " +
                                "сумма ${money(TRADE_BUDGET)} остаток ${money(account.cash)}"
                        )
                    }
                } else if (side == Signal.SELL) {
                    units = TRADE_BUDGET / candle.close
                    entry = candle.close
                    account.openShort(candle.close)
                    if (verbose) {
                        println(
                            "продажа BTCUSDT ${stamp(candle)} цена ${money(candle.close)} " +
                                "сумма ${money(TRADE_BUDGET)} остаток ${money(account.cash)}"
                        )
                    }
                }
            }
            assertTrue(account.cash >= -0.01, "тестовых денег не хватило на ${candle.tradingDate}")
        }
        assertEquals(0, account.lots, "последняя свеча должна закрыть позицию")
        assertTrue(abs(account.cash - account.expectedCash()) < 0.05)
        assertTrue(abs((pricePnl - commission) - (account.cash - STARTING_CASH)) < 0.05)
        val earned = account.cash - STARTING_CASH
        if (verbose) {
            println(
                "выходы у VWAP $atVwap, на конце сессии $atFlatten, " +
                    "цена сделок ${signed(pricePnl)}, комиссия ${money(commission)}"
            )
            println(
                "заключение: сделок ${account.closedTrades}, заработано ${signed(earned)}, " +
                    "лонги ${signed(longPnl)}, шорты ${signed(shortPnl)}, " +
                    "было ${money(STARTING_CASH)}, стало ${money(account.cash)}"
            )
        }
        return Score("возврат к VWAP со стохастиком", account.closedTrades, earned, longPnl, shortPnl)
    }

    private fun sessionVwap(series: List<Candle>): Double? {
        if (series.isEmpty()) {
            return null
        }
        val weights = series.map { candle -> if (candle.volume > 0.0) candle.volume else 1.0 }
        val weightSum = weights.sum()
        if (weightSum <= 0.0) {
            return null
        }
        val typical = series.map { candle -> (candle.high + candle.low + candle.close) / 3.0 }
        return typical.zip(weights).sumOf { (price, weight) -> price * weight } / weightSum
    }

    private fun slowStochastic(series: List<Candle>): Double? {
        if (series.size < STOCH_PERIOD + STOCH_SMOOTH - 1) {
            return null
        }
        val values = (0 until STOCH_SMOOTH).map { shift ->
            val end = series.size - shift
            rawStochastic(series.subList(end - STOCH_PERIOD, end)) ?: return null
        }
        return values.average()
    }

    private fun rawStochastic(window: List<Candle>): Double? {
        val low = window.minOf { candle -> candle.low }
        val high = window.maxOf { candle -> candle.high }
        val span = high - low
        if (span == 0.0) {
            return null
        }
        return (window.last().close - low) / span * 100.0
    }

    private fun twoCandles(candles: List<Candle>, index: Int, down: Boolean): Boolean {
        if (index < 1) {
            return false
        }
        val current = candles[index]
        val previous = candles[index - 1]
        return if (down) {
            current.close < current.open && previous.close < previous.open
        } else {
            current.close > current.open && previous.close > previous.open
        }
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

    private fun feeTooSmall(
        signal: Signal,
        price: Double,
        trend: Double?,
        target: Double?,
        cost: Double
    ): Boolean {
        if (signal != Signal.BUY && signal != Signal.SELL) {
            return false
        }
        if (trend == null || price == 0.0) {
            return true
        }
        if (abs(price - trend) / price <= cost) {
            return true
        }
        if (target == null) {
            return true
        }
        val room = if (signal == Signal.BUY) (target - price) / price else (price - target) / price
        return room <= cost
    }

    private fun shortSideClear(strategy: StackedIntradayStrategy, candle: Candle, minResolved: Int): Boolean {
        val selling = strategy.offeredVotes.mapNotNull { (name, value) ->
            if (!name.startsWith("camp-")) {
                return@mapNotNull null
            }
            val side = value.substringBefore(':')
            val weight = value.substringAfter(':', "").toDoubleOrNull() ?: 0.0
            if (side == Signal.SELL.name && weight > 0.0) name.removePrefix("camp-") else null
        }
        if (selling.isEmpty()) {
            return false
        }
        val key = "${candle.runId}|${candle.instrument.key}"
        val camps = strategy.exportSideJournals()[key].orEmpty()
        return selling.all { camp ->
            trimmedMeanPositive(camps[camp]?.get(ModelStack.SIDE_SELL).orEmpty(), minResolved)
        }
    }

    private fun trimmedMeanPositive(rows: List<Double>, minResolved: Int): Boolean {
        val recent = rows.takeLast(SCORE_WINDOW)
        if (recent.size < minResolved) {
            return false
        }
        val withoutBest = recent.toMutableList()
        withoutBest.remove(withoutBest.max())
        return withoutBest.isNotEmpty() && withoutBest.average() > 0.0
    }

    private data class EntryGate(
        val fee: Boolean = false,
        val shortJournal: Boolean = false,
        val regression: Boolean = false,
        val longOnly: Boolean = false,
        val onePerDay: Boolean = false,
        val targetMultiple: Double = 0.0,
        val holdBars: Int = 10,
        val fastPeriod: Int = 20,
        val minResolved: Int = 12
    )

    private fun dayKey(candle: Candle): String {
        val stamp = candle.candleTime?.take(10).orEmpty()
        return stamp.ifEmpty { candle.tradingDate.orEmpty() }
    }

    private fun targetTooClose(
        signal: Signal,
        price: Double,
        target: Double?,
        cost: Double,
        multiple: Double
    ): Boolean {
        if (signal != Signal.BUY && signal != Signal.SELL) {
            return false
        }
        if (target == null || price == 0.0) {
            return true
        }
        val room = if (signal == Signal.BUY) (target - price) / price else (price - target) / price
        return room <= cost * multiple
    }

    /**
     * Линейная регрессия хода на holdBars вперёд.
     * Учит только уже закрытые отрезки: доходность 1 и 10 свечей, расстояние до EMA(200) и EMA(20).
     * Вход остаётся закрытым, пока предсказанный ход не больше круговой комиссии.
     */
    private class ForwardReturnModel(
        private val horizon: Int,
        private val slowPeriod: Int,
        private val fastPeriod: Int,
        private val cost: Double
    ) {
        fun blocks(signal: Signal, closes: List<Double>, index: Int): Boolean {
            if (signal != Signal.BUY && signal != Signal.SELL) {
                return false
            }
            if (index < slowPeriod + horizon + MIN_SAMPLES) {
                return true
            }
            val prefix = closes.subList(0, index + 1)
            val slow = IndicatorMath.ema(prefix, slowPeriod)
            val fast = IndicatorMath.ema(prefix, fastPeriod)
            val beta = fit(prefix, slow, fast, index) ?: return true
            val row = features(prefix, slow, fast, index) ?: return true
            var predicted = 0.0
            for (i in beta.indices) {
                predicted += beta[i] * row[i]
            }
            if (!predicted.isFinite()) {
                return true
            }
            return when (signal) {
                Signal.BUY -> predicted <= cost
                Signal.SELL -> -predicted <= cost
                Signal.HOLD -> false
            }
        }

        private fun fit(
            closes: List<Double>,
            slow: List<Double?>,
            fast: List<Double?>,
            index: Int
        ): DoubleArray? {
            val lastTrain = index - horizon - 1
            if (lastTrain < slowPeriod) {
                return null
            }
            val start = maxOf(slowPeriod, lastTrain - TRAIN + 1)
            val width = FEATURES
            val xtx = Array(width) { DoubleArray(width) }
            val xty = DoubleArray(width)
            var used = 0
            for (i in start..lastTrain) {
                val row = features(closes, slow, fast, i) ?: continue
                val price = closes[i]
                if (price == 0.0) {
                    continue
                }
                val future = closes[i + horizon] / price - 1.0
                if (!future.isFinite()) {
                    continue
                }
                used += 1
                for (r in 0 until width) {
                    xty[r] += row[r] * future
                    for (c in 0 until width) {
                        xtx[r][c] += row[r] * row[c]
                    }
                }
            }
            if (used < MIN_SAMPLES) {
                return null
            }
            for (i in 1 until width) {
                xtx[i][i] += RIDGE
            }
            return solve(xtx, xty)
        }

        private fun features(
            closes: List<Double>,
            slow: List<Double?>,
            fast: List<Double?>,
            index: Int
        ): DoubleArray? {
            if (index < 10 || index > closes.lastIndex) {
                return null
            }
            val price = closes[index]
            val slowValue = slow.getOrNull(index) ?: return null
            val fastValue = fast.getOrNull(index) ?: return null
            if (price == 0.0) {
                return null
            }
            return doubleArrayOf(
                1.0,
                closes[index] / closes[index - 1] - 1.0,
                closes[index] / closes[index - 10] - 1.0,
                (price - slowValue) / price,
                (price - fastValue) / price
            )
        }

        private fun solve(matrix: Array<DoubleArray>, target: DoubleArray): DoubleArray? {
            val width = target.size
            val rows = Array(width) { row ->
                DoubleArray(width + 1) { col ->
                    if (col == width) target[row] else matrix[row][col]
                }
            }
            for (col in 0 until width) {
                var pivot = col
                for (row in col + 1 until width) {
                    if (abs(rows[row][col]) > abs(rows[pivot][col])) {
                        pivot = row
                    }
                }
                if (abs(rows[pivot][col]) < 1e-12) {
                    return null
                }
                val swap = rows[col]
                rows[col] = rows[pivot]
                rows[pivot] = swap
                val scale = rows[col][col]
                for (colIndex in col..width) {
                    rows[col][colIndex] /= scale
                }
                for (row in 0 until width) {
                    if (row == col) {
                        continue
                    }
                    val factor = rows[row][col]
                    for (colIndex in col..width) {
                        rows[row][colIndex] -= factor * rows[col][colIndex]
                    }
                }
            }
            return DoubleArray(width) { row -> rows[row][width] }
        }

        companion object {
            private const val FEATURES: Int = 5
            private const val TRAIN: Int = 800
            private const val MIN_SAMPLES: Int = 80
            private const val RIDGE: Double = 1e-3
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

    private fun worksFor(
        horizon: String,
        candles: List<Candle>,
        ticker: String,
        config: EnvConfig,
        tail: Int,
        cost: Double,
        holdBars: Int,
        fastEma: Int,
        experts: List<TradingExpert>,
        titles: Set<String>? = null
    ): List<Work> {
        val window = BARS_PER_SESSION + tail
        fun stack(
            title: String,
            minCamps: Int,
            ema: Boolean = false,
            resetLong: Boolean = false,
            resetSession: Boolean = false,
            onClosed: (Boolean, Double, Candle) -> Unit = { _, _, _ -> },
            denyEntry: (Signal, Candle, List<Candle>) -> Boolean = { _, _, _ -> false }
        ): Score {
            return replay(
                title = title,
                ticker = ticker,
                candles = candles,
                strategy = config.intradayStrategy(minCamps = minCamps),
                windowLimit = window,
                previousTail = tail,
                verbose = false,
                useEmaFilter = ema,
                resetAfterWinningLong = resetLong,
                resetJournalEachSession = resetSession,
                onClosed = onClosed,
                denyEntry = denyEntry
            )
        }
        val jobs = mutableListOf<() -> Score>()
        fun add(title: String, job: () -> Score) {
            if (titles == null || title in titles) {
                jobs += job
            }
        }
        add("мой: один лагерь + EMA(200)") { stack("мой: один лагерь + EMA(200)", minCamps = 1, ema = true) }
        add("возврат к VWAP со стохастиком") { replayVwapStoch(candles, cost, verbose = false) }
        add("один лагерь без фильтра") { stack("один лагерь без фильтра", minCamps = 1) }
        add("два лагеря") { stack("два лагеря", minCamps = 2) }
        add("два лагеря + EMA(200)") { stack("два лагеря + EMA(200)", minCamps = 2, ema = true) }
        add("сброс после прибыльного лонга") { stack("сброс после прибыльного лонга", minCamps = 1, ema = true, resetLong = true) }
        add("новый журнал каждую сессию") { stack("новый журнал каждую сессию", minCamps = 1, ema = true, resetSession = true) }
        add("шорт запрещён выше VWAP") {
            stack("шорт запрещён выше VWAP", minCamps = 1) { signal, candle, view ->
                if (signal != Signal.SELL) {
                    false
                } else {
                    val prior = view.filter { bar -> bar.tradingDate == candle.tradingDate }.dropLast(1)
                    val vwap = sessionVwap(prior)
                    vwap != null && candle.close > vwap
                }
            }
        }
        add("после двух убыточных шортов шорты закрыты") {
            var day = ""
            var losses = 0
            stack(
                title = "после двух убыточных шортов шорты закрыты",
                minCamps = 1,
                onClosed = { long, earned, candle ->
                    if (!long && earned < 0.0 && candle.tradingDate == day) {
                        losses += 1
                    }
                },
                denyEntry = { signal, candle, _ ->
                    if (candle.tradingDate != day) {
                        day = candle.tradingDate.orEmpty()
                        losses = 0
                    }
                    signal == Signal.SELL && losses >= 2
                }
            )
        }
        add("пауза 20 свечей после убыточного шорта") {
            var left = 0
            stack(
                title = "пауза 20 свечей после убыточного шорта",
                minCamps = 1,
                onClosed = { long, earned, _ ->
                    if (!long && earned < 0.0) {
                        left = 20
                    }
                },
                denyEntry = { _, _, _ ->
                    if (left > 0) {
                        left -= 1
                        true
                    } else {
                        false
                    }
                }
            )
        }
        add("подушка на всём ряде, один лагерь + EMA(200)") {
            var realized = 0.0
            var closedOnce = false
            stack(
                title = "подушка на всём ряде, один лагерь + EMA(200)",
                minCamps = 1,
                ema = true,
                onClosed = { _, earned, _ ->
                    closedOnce = true
                    realized += earned
                },
                denyEntry = { signal, candle, view ->
                    val stop = stackStop(experts, view, signal)
                    when {
                        stop == null -> true
                        closedOnce && realized <= 0.0 -> true
                        realized > 0.0 -> abs(candle.close - stop) / candle.close * TRADE_BUDGET > realized / 2.0
                        else -> false
                    }
                }
            )
        }
        add("один лагерь да на обоих окнах") {
            scoreManaged("один лагерь да на обоих окнах", candles, holdBars, cost) { index, candle, _, lots, _ ->
                if (lots != 0) {
                    Action()
                } else {
                    val prefix = candles.subList(0, index + 1)
                    val fresh = campYes(sessionWindow(prefix, tail), experts, candle.close, cost)
                    val full = campYes(prefix, experts, candle.close, cost)
                    val sides = fresh.filter { (camp, side) -> side != Signal.HOLD && side == full[camp] }.values.toSet()
                    if (sides.size == 1) Action(sides.first()) else Action()
                }
            }
        }
        add("два лагеря, да на любом окне") {
            scoreManaged("два лагеря, да на любом окне", candles, holdBars, cost) { index, candle, _, lots, _ ->
                if (lots != 0) {
                    Action()
                } else {
                    val prefix = candles.subList(0, index + 1)
                    val fresh = campYes(sessionWindow(prefix, tail), experts, candle.close, cost)
                    val full = campYes(prefix, experts, candle.close, cost)
                    val sides = listOf(ModelStack.CAMP_REVERSION, ModelStack.CAMP_CONTINUATION, ModelStack.CAMP_BREAKOUT)
                        .map { camp -> fresh[camp].takeUnless { it == null || it == Signal.HOLD } ?: full[camp] ?: Signal.HOLD }
                    val buy = sides.count { it == Signal.BUY }
                    val sell = sides.count { it == Signal.SELL }
                    when {
                        buy >= 2 && buy > sell -> Action(Signal.BUY)
                        sell >= 2 && sell > buy -> Action(Signal.SELL)
                        else -> Action()
                    }
                }
            }
        }
        add("лагерь на обоих окнах и второй хотя бы на одном") {
            scoreManaged("лагерь на обоих окнах и второй хотя бы на одном", candles, holdBars, cost) { index, candle, _, lots, _ ->
                if (lots != 0) {
                    Action()
                } else {
                    val prefix = candles.subList(0, index + 1)
                    val fresh = campYes(sessionWindow(prefix, tail), experts, candle.close, cost)
                    val full = campYes(prefix, experts, candle.close, cost)
                    val both = fresh.filter { (camp, side) -> side != Signal.HOLD && side == full[camp] }
                    val side = both.values.firstOrNull { agreed ->
                        val other = (fresh.keys + full.keys).any { camp ->
                            camp !in both.keys && (fresh[camp] == agreed || full[camp] == agreed)
                        }
                        other
                    }
                    if (side == null) Action() else Action(side)
                }
            }
        }
        experts.forEach { expert ->
            val title = soloTitle(expert.name)
            add(title) {
                scoreManaged(title, candles, holdBars, cost) { _, _, session, lots, _ ->
                    if (lots != 0) {
                        Action()
                    } else {
                        val reading = expert.read(session)
                        if (!reading.ready || reading.signal == Signal.HOLD) Action() else Action(reading.signal, reading.stop, reading.target)
                    }
                }
            }
        }
        add("закрытие от одного чужого лагеря") { regroup("закрытие от одного чужого лагеря", candles, holdBars, cost, experts, against = 1) }
        add("закрытие от двух чужих лагерей") { regroup("закрытие от двух чужих лагерей", candles, holdBars, cost, experts, against = 2) }
        add("пол сессии: VWAP и EMA($fastEma)") {
            val vwap = experts.first { expert -> expert.name == VwapExpert.NAME }
            var usedDay = ""
            scoreManaged("пол сессии: VWAP и EMA($fastEma)", candles, holdBars, cost) { _, candle, session, lots, _ ->
                if (lots != 0 || candle.tradingDate == usedDay) {
                    Action()
                } else {
                    val reading = vwap.read(session)
                    val ema = IndicatorMath.ema(session.map { bar -> bar.close }, fastEma).last()
                    val side = when {
                        ema == null || reading.signal == Signal.HOLD -> Signal.HOLD
                        reading.signal == Signal.BUY && candle.close > ema -> Signal.BUY
                        reading.signal == Signal.SELL && candle.close < ema -> Signal.SELL
                        else -> Signal.HOLD
                    }
                    if (side == Signal.HOLD) {
                        Action()
                    } else {
                        usedDay = candle.tradingDate.orEmpty()
                        Action(side, reading.stop, reading.target)
                    }
                }
            }
        }
        return jobs.map { run -> Work(horizon, run) }
    }

    private fun regroup(
        title: String,
        candles: List<Candle>,
        holdBars: Int,
        cost: Double,
        experts: List<TradingExpert>,
        against: Int
    ): Score {
        return scoreManaged(title, candles, holdBars, cost) { _, _, session, lots, held ->
            val camps = regrouped(experts, session)
            val opposite = if (held?.buy == true) Signal.SELL else Signal.BUY
            if (lots != 0 && camps.values.count { side -> side == opposite } >= against) {
                Action(close = true)
            } else if (lots != 0) {
                Action()
            } else {
                val sides = camps.values.filter { side -> side != Signal.HOLD }.toSet()
                if (sides.size == 1) Action(sides.first()) else Action()
            }
        }
    }

    private fun regrouped(experts: List<TradingExpert>, session: List<Candle>): Map<String, Signal> {
        val readings = experts.map { expert -> expert.read(session) }
        fun signalOf(name: String): Signal = readings.first { reading -> reading.name == name }.signal
        val higher = signalOf(HigherTimeframeExpert.NAME)
        val trend = signalOf(TrendExpert.NAME)
        val soldiers = signalOf(ThreeSoldiersExpert.NAME)
        val squeeze = signalOf(BollingerSqueezeExpert.NAME)
        val range = signalOf(RangeBreakExpert.NAME)
        return mapOf(
            ModelStack.CAMP_REVERSION to oneSide(
                readings.filter { reading ->
                    reading.name == RsiExpert.NAME || reading.name == VwapExpert.NAME ||
                        reading.name == LiquidityExpert.NAME || reading.name == CandlestickExpert.NAME
                }
            ),
            ModelStack.CAMP_CONTINUATION to if (higher != Signal.HOLD && (trend == higher || soldiers == higher)) higher else Signal.HOLD,
            ModelStack.CAMP_BREAKOUT to if (squeeze != Signal.HOLD && squeeze == range) squeeze else Signal.HOLD
        )
    }

    private fun oneSide(readings: List<ExpertReading>): Signal {
        val sides = readings.filter { reading -> reading.ready && reading.signal != Signal.HOLD }
            .map { reading -> reading.signal }
            .toSet()
        return if (sides.size == 1) sides.first() else Signal.HOLD
    }

    private fun scoreManaged(
        title: String,
        candles: List<Candle>,
        holdBars: Int,
        cost: Double,
        decide: (index: Int, candle: Candle, session: List<Candle>, lots: Int, held: Held?) -> Action
    ): Score {
        val account = PaperAccount(STARTING_CASH, TRADE_BUDGET, cost)
        var held: Held? = null
        var longPnl = 0.0
        var shortPnl = 0.0
        candles.forEachIndexed { index, candle ->
            val session = candles.subList(0, index + 1).takeLastWhile { bar -> bar.tradingDate == candle.tradingDate }
            val open = held
            val bars = if (open == null) 0 else index - open.entryIndex
            val action = decide(index, candle, session, account.lots, open)
            val flatten = candle.sessionPhase == "FLATTEN"
            val barrier = open != null && hitBarrier(candle, open)
            if (open != null && (flatten || barrier || bars >= holdBars || action.close)) {
                val earned = account.close(candle.close)
                if (open.buy) longPnl += earned else shortPnl += earned
                held = null
            } else if (open == null && !flatten && action.signal != Signal.HOLD) {
                if (action.signal == Signal.BUY) {
                    account.openLong(candle.close)
                    held = Held(true, index, action.stop, action.target)
                } else {
                    account.openShort(candle.close)
                    held = Held(false, index, action.stop, action.target)
                }
            }
            assertTrue(account.cash >= -0.01, "тестовых денег не хватило на ${candle.tradingDate}")
        }
        assertEquals(0, account.lots, "последняя свеча должна закрыть позицию")
        return Score(title, account.closedTrades, account.cash - STARTING_CASH, longPnl, shortPnl)
    }

    private fun hitBarrier(candle: Candle, open: Held): Boolean {
        return if (open.buy) {
            (open.stop != null && candle.low <= open.stop) || (open.target != null && candle.high >= open.target)
        } else {
            (open.stop != null && candle.high >= open.stop) || (open.target != null && candle.low <= open.target)
        }
    }

    private fun campYes(
        series: List<Candle>,
        experts: List<TradingExpert>,
        close: Double,
        cost: Double
    ): Map<String, Signal> {
        if (series.isEmpty()) {
            return emptyMap()
        }
        return experts.map { expert -> expert.read(series) }
            .groupBy { reading -> campOf(reading.name) }
            .mapValues { (_, members) ->
                val side = vote(members)
                val level = priced(members, side)
                if (side != Signal.HOLD && level != null && projected(level, close, cost)) side else Signal.HOLD
            }
    }

    private fun stackStop(experts: List<TradingExpert>, series: List<Candle>, signal: Signal): Double? {
        val readings = experts.map { expert -> expert.read(series) }
        val winning = readings.groupBy { reading -> campOf(reading.name) }
            .filter { (_, members) -> vote(members) == signal }
            .values
            .flatten()
        return priced(winning, signal)?.stop
    }

    private fun vote(members: List<ExpertReading>): Signal {
        val active = members.filter { reading -> reading.ready && reading.signal != Signal.HOLD }
        val buy = active.count { reading -> reading.signal == Signal.BUY }
        val sell = active.count { reading -> reading.signal == Signal.SELL }
        return when {
            buy >= MIN_RULES && buy > sell -> Signal.BUY
            sell >= MIN_RULES && sell > buy -> Signal.SELL
            else -> Signal.HOLD
        }
    }

    private fun priced(members: List<ExpertReading>, signal: Signal): ExpertReading? {
        val levels = members.filter { reading ->
            reading.signal == signal && reading.stop != null && reading.target != null &&
                if (signal == Signal.BUY) reading.stop < reading.target else reading.target < reading.stop
        }
        return if (signal == Signal.BUY) {
            levels.maxByOrNull { reading -> reading.stop ?: Double.NEGATIVE_INFINITY }
        } else {
            levels.minByOrNull { reading -> reading.stop ?: Double.POSITIVE_INFINITY }
        }
    }

    private fun projected(level: ExpertReading, close: Double, cost: Double): Boolean {
        val target = level.target ?: return false
        return if (level.signal == Signal.BUY) target - close > cost * close else close - target > cost * close
    }

    private fun campOf(name: String): String {
        return when (name) {
            RsiExpert.NAME, VwapExpert.NAME, CandlestickExpert.NAME, LiquidityExpert.NAME -> ModelStack.CAMP_REVERSION
            TrendExpert.NAME, HigherTimeframeExpert.NAME, ThreeSoldiersExpert.NAME -> ModelStack.CAMP_CONTINUATION
            BollingerSqueezeExpert.NAME, RangeBreakExpert.NAME -> ModelStack.CAMP_BREAKOUT
            else -> name
        }
    }

    private fun soloTitle(name: String): String {
        return when (name) {
            RsiExpert.NAME -> "RSI"
            BollingerSqueezeExpert.NAME -> "сжатие Боллинджера"
            HigherTimeframeExpert.NAME -> "старший интервал"
            VwapExpert.NAME -> "VWAP"
            TrendExpert.NAME -> "EMA / MACD"
            ThreeSoldiersExpert.NAME -> "три солдата"
            LiquidityExpert.NAME -> "ложный пробой"
            CandlestickExpert.NAME -> "свечные модели"
            RangeBreakExpert.NAME -> "импульс из диапазона"
            else -> name
        }
    }

    private fun paperExperts(config: EnvConfig): List<TradingExpert> {
        val loaded = ConfigFactory.load()
        fun number(path: String): Int = loaded.getInt("quiet-water.strategy.$path")
        fun fraction(path: String): Double = loaded.getDouble("quiet-water.strategy.$path")
        val parameters = StackParameters(
            emaPeriod = number("ema-period"),
            emaFastPeriod = number("ema-fast-period"),
            bollingerPeriod = number("bollinger-period"),
            bollingerMultiplier = fraction("bollinger-multiplier"),
            macdFast = number("macd-fast"),
            macdSlow = number("macd-slow"),
            macdSignal = number("macd-signal"),
            higherFactor = number("higher-factor"),
            higherEmaPeriod = number("higher-ema-period"),
            volumeLookback = number("volume-lookback"),
            rangeLookback = number("range-lookback"),
            minResolved = number("min-resolved"),
            dojiBodyRatio = fraction("doji-body-ratio"),
            vwapBand = fraction("vwap-band"),
            vwapMinimum = number("vwap-minimum"),
            squeezeLookback = number("squeeze-lookback"),
            squeezeRatio = fraction("squeeze-ratio"),
            emaTrendPeriod = number("ema-trend-period"),
            grabLookback = number("grab-lookback"),
            roundTripCost = fraction("round-trip-cost")
        )
        val walk = config.walkForwardParameters
        return listOf(
            RsiExpert(walk.rsiPeriod, walk.rsiOversold, walk.rsiOverbought),
            TrendExpert(parameters),
            VwapExpert(parameters),
            BollingerSqueezeExpert(parameters),
            ThreeSoldiersExpert(parameters),
            CandlestickExpert(parameters),
            LiquidityExpert(parameters),
            RangeBreakExpert(parameters),
            HigherTimeframeExpert(parameters)
        )
    }

    private data class Score(
        val title: String,
        val trades: Int,
        val earned: Double,
        val longs: Double,
        val shorts: Double
    )

    private data class Work(
        val horizon: String,
        val run: () -> Score,
        val series: String = ""
    )

    private data class Held(
        val buy: Boolean,
        val entryIndex: Int,
        val stop: Double?,
        val target: Double?
    )

    private data class Action(
        val signal: Signal = Signal.HOLD,
        val stop: Double? = null,
        val target: Double? = null,
        val close: Boolean = false
    )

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
        const val PINNED_START: String = "2021-08-15"
        const val PAUSE_BARS: Int = 10
        const val STOCH_PERIOD: Int = 14
        const val STOCH_SMOOTH: Int = 3
        const val STOCH_OVERSOLD: Double = 20.0
        const val STOCH_OVERBOUGHT: Double = 80.0
        private const val MIN_RULES: Int = 2
        const val RANDOM_WINDOWS: Int = 10
        const val SCORE_WINDOW: Int = 20
        val KNOWN_MONTHS: List<LocalDate> = listOf(
            LocalDate.of(2025, 4, 5),
            LocalDate.of(2020, 7, 18),
            LocalDate.of(2023, 7, 10),
            LocalDate.of(2026, 3, 3),
            LocalDate.of(2024, 12, 11),
            LocalDate.of(2025, 3, 11),
            LocalDate.of(2024, 4, 13),
            LocalDate.of(2025, 1, 30),
            LocalDate.of(2022, 1, 8),
            LocalDate.of(2022, 12, 20)
        )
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
