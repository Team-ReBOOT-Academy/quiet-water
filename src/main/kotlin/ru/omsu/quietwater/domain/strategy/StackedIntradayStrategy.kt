package ru.omsu.quietwater.domain.strategy

import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.expert.BollingerSqueezeExpert
import ru.omsu.quietwater.domain.expert.CandlestickExpert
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
import ru.omsu.quietwater.domain.walkforward.WalkForwardParameters

/**
 * Публикуемый сигнал собирает три лагеря: возврат, продолжение и пробой.
 * Сторона лагеря появляется от двух согласных правил, сделка — от minCamps допущенных лагерей.
 * Журнал выходов хранится по инструменту. В него пишется закрытие свечи выхода минус комиссия.
 * Позиция одна. Закрытие — через M свечей, по стопу или тейку, либо в FLATTEN и OUTSIDE_MAIN_SESSION.
 * Ни текущий сигнал, ни оценка не читают свечу, которой ещё нет в ряду.
 */
class StackedIntradayStrategy(
    private val parameters: WalkForwardParameters,
    private val stackParameters: StackParameters,
    private val openQuantity: Int = 1,
    experts: List<TradingExpert>? = null,
    minCamps: Int = ModelStack.MIN_CAMPS,
    private val trendFilter: Boolean = false
) {
    private val rsiExpert = RsiExpert(
        period = parameters.rsiPeriod,
        oversold = parameters.rsiOversold,
        overbought = parameters.rsiOverbought
    )
    private val positions = mutableMapOf<String, OpenPosition>()
    private val remembered = mutableMapOf<String, Remembered>()
    private val algorithms: List<TradingExpert> = experts ?: listOf(
        rsiExpert,
        TrendExpert(stackParameters),
        VwapExpert(stackParameters),
        BollingerSqueezeExpert(stackParameters),
        ThreeSoldiersExpert(stackParameters),
        CandlestickExpert(stackParameters),
        LiquidityExpert(stackParameters),
        RangeBreakExpert(stackParameters),
        HigherTimeframeExpert(stackParameters)
    )
    private val modelStack = ModelStack(
        experts = algorithms,
        horizon = parameters.horizon,
        scoreWindow = parameters.scoreWindow,
        minResolved = stackParameters.minResolved,
        threshold = parameters.passThreshold,
        roundTripCost = stackParameters.roundTripCost,
        minCamps = minCamps
    )

    init {
        require(parameters.learnSize >= rsiExpert.minimumCandles) { "Окно N должно вмещать минимум свечей RSI" }
        require(parameters.examSize > parameters.horizon) { "Экзамен K должен быть длиннее горизонта M" }
        require(openQuantity > 0) { "Размер открытия должен быть положительным" }
    }

    var blockEntry: (Signal) -> Boolean = { false }
    var offeredStop: Double? = null
    var offeredTarget: Double? = null
    var offeredVotes: Map<String, String> = emptyMap()

    val windowSize: Int = parameters.learnSize
    val minimumCandles: Int = rsiExpert.minimumCandles
    val historyLimit: Int = maxOf(
        parameters.learnSize + parameters.examSize + parameters.horizon + parameters.scoreWindow,
        stackParameters.emaPeriod + parameters.scoreWindow,
        stackParameters.emaTrendPeriod + parameters.scoreWindow,
        stackParameters.higherFactor * stackParameters.higherEmaPeriod + parameters.scoreWindow
    )

    fun decide(history: List<Candle>): StrategyDecision {
        if (history.isEmpty()) {
            return hold(
                reason = "окно инструмента пусто",
                dataQuality = DATA_OK,
                warmup = true,
                candle = null,
                lots = 0,
                phase = PHASE_LEARN
            )
        }
        val current = history.last()
        val key = positionKey(current)
        val previous = remembered[key]
        if (previous != null && previous.sequenceNumber == current.sequenceNumber) {
            return previous.decision
        }
        val decision = evaluate(history, current, key)
        remembered[key] = Remembered(current.sequenceNumber, decision)
        return decision
    }

    private fun evaluate(history: List<Candle>, current: Candle, key: String): StrategyDecision {
        val day = current.tradingDate?.trim().orEmpty()
        val series = if (day.isEmpty()) history else history.filter { it.tradingDate == current.tradingDate }
        val open = positions[key]
        val lots = open?.lots ?: 0
        val session = current.sessionPhase?.trim().orEmpty()
        if (isOutOfOrder(series)) {
            return hold(
                reason = "свеча пришла раньше предыдущей той же даты, новая позиция не открывается",
                dataQuality = DATA_DEGRADED,
                warmup = false,
                candle = current,
                lots = lots,
                phase = PHASE_HALT
            )
        }
        modelStack.observe(history)
        val barsHeld = if (open == null) 0 else series.count { it.sequenceNumber > open.entrySequence }
        val barrier = if (open == null) null else barrierReason(current, open)
        if (open != null && (isSessionClose(session) || barsHeld >= parameters.horizon || barrier != null)) {
            val reason = when {
                isSessionClose(session) -> sessionReason(session, barsHeld)
                barrier != null -> barrier
                else -> sessionReason(session, barsHeld)
            }
            return close(current, open.lots, reason)
        }
        if (isSessionClose(session)) {
            return hold(
                reason = "фаза $session, новая позиция не открывается",
                dataQuality = DATA_OK,
                warmup = false,
                candle = current,
                lots = 0,
                phase = PHASE_HALT
            )
        }
        if (open != null) {
            return hold(
                reason = "позиция $lots лот уже открыта, докупка и переворот запрещены",
                dataQuality = DATA_OK,
                warmup = false,
                candle = current,
                lots = lots,
                phase = PHASE_TRADE
            )
        }
        val vote = modelStack.decide(series)
        if (vote.warmup || vote.signal == Signal.HOLD) {
            return hold(
                reason = vote.reason,
                dataQuality = DATA_OK,
                warmup = vote.warmup,
                candle = current,
                lots = 0,
                phase = if (vote.warmup) PHASE_LEARN else PHASE_HALT,
                votes = vote.votes
            )
        }
        offeredStop = vote.stop
        offeredTarget = vote.target
        offeredVotes = vote.votes
        if (trendFilter && trendBlocks(history, vote.signal)) {
            return hold(
                reason = "закрытие не по сторону EMA(${stackParameters.emaTrendPeriod})",
                dataQuality = DATA_OK,
                warmup = false,
                candle = current,
                lots = 0,
                phase = PHASE_HALT,
                votes = vote.votes
            )
        }
        if (blockEntry(vote.signal)) {
            return hold(
                reason = "новый вход отфильтрован",
                dataQuality = DATA_OK,
                warmup = false,
                candle = current,
                lots = 0,
                phase = PHASE_HALT,
                votes = vote.votes
            )
        }
        val nextLots = if (vote.signal == Signal.BUY) openQuantity else -openQuantity
        positions[key] = OpenPosition(
            lots = nextLots,
            entrySequence = current.sequenceNumber,
            stop = vote.stop,
            target = vote.target
        )
        return StrategyDecision(
            signal = vote.signal,
            confidence = vote.confidence,
            suggestedQuantity = openQuantity,
            dataQuality = DATA_OK,
            reason = vote.reason,
            metadata = withVotes(
                baseMetadata(current, warmup = false, lots = nextLots, phase = PHASE_TRADE),
                vote.votes
            )
        )
    }

    private fun trendBlocks(history: List<Candle>, signal: Signal): Boolean {
        val period = stackParameters.emaTrendPeriod
        val currentDate = history.last().tradingDate
        val current = if (currentDate.isNullOrBlank()) {
            history
        } else {
            history.filter { candle -> candle.tradingDate == currentDate }
        }
        val previous = if (currentDate.isNullOrBlank()) {
            emptyList()
        } else {
            history.filter { candle -> candle.tradingDate != currentDate }.takeLast(period)
        }
        val trend = IndicatorMath.ema((previous + current).map { candle -> candle.close }, period).last()
        val close = history.last().close
        return trend == null ||
            (signal == Signal.BUY && close <= trend) ||
            (signal == Signal.SELL && close >= trend)
    }

    private fun barrierReason(current: Candle, open: OpenPosition): String? {
        return if (open.lots > 0) {
            when {
                open.stop != null && current.low <= open.stop -> "стоп ${open.stop}: закрытие длинной позиции без переворота"
                open.target != null && current.high >= open.target -> "тейк ${open.target}: закрытие длинной позиции без переворота"
                else -> null
            }
        } else {
            when {
                open.stop != null && current.high >= open.stop -> "стоп ${open.stop}: закрытие короткой позиции без переворота"
                open.target != null && current.low <= open.target -> "тейк ${open.target}: закрытие короткой позиции без переворота"
                else -> null
            }
        }
    }

    private fun close(current: Candle, lots: Int, reason: String): StrategyDecision {
        positions.remove(positionKey(current))
        val signal = if (lots > 0) Signal.SELL else Signal.BUY
        return StrategyDecision(
            signal = signal,
            confidence = 1.0,
            suggestedQuantity = kotlin.math.abs(lots),
            dataQuality = DATA_OK,
            reason = reason,
            metadata = baseMetadata(current, warmup = false, lots = 0, phase = PHASE_TRADE) + mapOf(
                "positionEffect" to "CLOSE",
                "targetPosition" to "0"
            )
        )
    }

    private fun sessionReason(session: String, barsHeld: Int): String {
        return if (isSessionClose(session)) {
            "фаза $session: закрытие внутридневной позиции без переворота"
        } else {
            "прошло $barsHeld свечей при горизонте ${parameters.horizon}: закрытие позиции без переворота"
        }
    }

    private fun hold(
        reason: String,
        dataQuality: String,
        warmup: Boolean,
        candle: Candle?,
        lots: Int,
        phase: String,
        confidence: Double = 0.0,
        votes: Map<String, String> = emptyMap()
    ): StrategyDecision {
        val metadata = if (candle == null) {
            mapOf(
                "strategy" to STRATEGY_NAME,
                "warmup" to warmup.toString(),
                "minimumCandles" to minimumCandles.toString(),
                "windowSize" to windowSize.toString(),
                "phase" to phase
            )
        } else {
            baseMetadata(candle, warmup, lots, phase)
        }
        return StrategyDecision(
            signal = Signal.HOLD,
            confidence = confidence.coerceIn(0.0, 1.0),
            suggestedQuantity = 0,
            dataQuality = dataQuality,
            reason = reason,
            metadata = withVotes(metadata, votes)
        )
    }

    private fun withVotes(metadata: Map<String, String>, votes: Map<String, String>): Map<String, String> {
        return metadata + votes.mapKeys { (name, _) -> "model.$name" }
    }

    private fun baseMetadata(candle: Candle, warmup: Boolean, lots: Int, phase: String): Map<String, String> {
        return mapOf(
            "strategy" to STRATEGY_NAME,
            "warmup" to warmup.toString(),
            "minimumCandles" to minimumCandles.toString(),
            "windowSize" to windowSize.toString(),
            "tradingDate" to candle.tradingDate.orEmpty(),
            "sessionPhase" to candle.sessionPhase.orEmpty(),
            "positionLots" to lots.toString(),
            "phase" to phase
        )
    }

    private fun isSessionClose(session: String): Boolean {
        return session == PHASE_FLATTEN || session == PHASE_OUTSIDE
    }

    private fun isOutOfOrder(series: List<Candle>): Boolean {
        val previous = series.dropLast(1).lastOrNull() ?: return false
        return series.last().sequenceNumber < previous.sequenceNumber
    }

    fun exportPositions(): List<StoredPosition> {
        return positions.map { (key, open) ->
            val tradingDate = key.substringAfterLast('|')
            val withoutDate = key.substringBeforeLast('|')
            StoredPosition(
                runId = withoutDate.substringBeforeLast('|'),
                instrument = withoutDate.substringAfterLast('|'),
                tradingDate = tradingDate,
                lots = open.lots,
                entrySequence = open.entrySequence,
                stop = open.stop,
                target = open.target
            )
        }
    }

    fun exportJournals(): Map<String, Map<String, List<Double>>> = modelStack.exportJournals()

    fun exportSideJournals(): Map<String, Map<String, Map<String, List<Double>>>> = modelStack.exportSideJournals()

    fun exportExits(): Map<String, Set<String>> = modelStack.exportExits()

    fun restore(
        storedPositions: List<StoredPosition>,
        journals: Map<String, Map<String, List<Double>>>,
        exits: Map<String, Set<String>>
    ) {
        positions.clear()
        storedPositions.forEach { row ->
            positions[positionKey(row.runId, row.instrument, row.tradingDate)] = OpenPosition(
                lots = row.lots,
                entrySequence = row.entrySequence,
                stop = row.stop,
                target = row.target
            )
        }
        modelStack.restore(journals, exits)
    }

    private fun positionKey(candle: Candle): String {
        return positionKey(candle.runId, candle.instrument.key, candle.tradingDate.orEmpty())
    }

    private fun positionKey(runId: String, instrument: String, tradingDate: String): String {
        return "$runId|$instrument|$tradingDate"
    }

    private data class OpenPosition(
        val lots: Int,
        val entrySequence: Long,
        val stop: Double?,
        val target: Double?
    )

    private data class Remembered(val sequenceNumber: Long, val decision: StrategyDecision)

    companion object {
        const val STRATEGY_NAME: String = "stacked-intraday"
        const val PHASE_LEARN: String = "LEARN"
        const val PHASE_EXAM: String = "EXAM"
        const val PHASE_TRADE: String = "TRADE"
        const val PHASE_HALT: String = "HALT"
        const val PHASE_FLATTEN: String = "FLATTEN"
        const val PHASE_OUTSIDE: String = "OUTSIDE_MAIN_SESSION"
        const val DATA_OK: String = "OK"
        const val DATA_DEGRADED: String = "DEGRADED"
    }
}

data class StoredPosition(
    val runId: String,
    val instrument: String,
    val tradingDate: String,
    val lots: Int,
    val entrySequence: Long,
    val stop: Double?,
    val target: Double?
)

data class StrategyDecision(
    val signal: Signal,
    val confidence: Double,
    val suggestedQuantity: Int,
    val dataQuality: String,
    val reason: String,
    val metadata: Map<String, String>
) {
    init {
        require(confidence in 0.0..1.0) { "confidence должен быть от 0 до 1" }
        require(reason.isNotBlank()) { "reason не может быть пустым" }
        require(metadata.isNotEmpty()) { "metadata не может быть пустым" }
    }
}
