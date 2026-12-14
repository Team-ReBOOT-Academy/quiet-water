package ru.omsu.quietwater.domain.expert

import ru.omsu.quietwater.domain.candle.Candle
import ru.omsu.quietwater.domain.signal.Signal
import java.util.Locale

/**
 * Эксперты сложены в три лагеря. Сторона лагеря есть, только если за неё хотя бы два правила.
 * Сделка открывается, только если на одной стороне набралось minCamps допущенных лагерей.
 * Журнал лагеря хранится по инструменту и не сбрасывается на новой tradingDate.
 * В журнал пишется закрытие свечи выхода, как на платформе, минус круговая комиссия.
 * Допуск требует minResolved выходов и положительное среднее после удаления самой большой прибыли.
 */
class ModelStack(
    private val experts: List<TradingExpert>,
    private val horizon: Int,
    private val scoreWindow: Int,
    private val minResolved: Int,
    private val threshold: Double,
    private val roundTripCost: Double,
    private val minCamps: Int = MIN_CAMPS
) {
    private val journal = mutableMapOf<String, MutableMap<String, ArrayDeque<Double>>>()
    private val sideJournal = mutableMapOf<String, MutableMap<String, MutableMap<String, ArrayDeque<Double>>>>()
    private val seenExits = mutableMapOf<String, MutableSet<String>>()

    init {
        require(roundTripCost >= 0.0) { "Круговая комиссия не может быть отрицательной" }
        require(scoreWindow > 1) { "Окно журнала должно вмещать больше одной сделки" }
        require(minCamps >= 1) { "Для входа нужен хотя бы один лагерь" }
    }

    fun observe(candles: List<Candle>) {
        candles.groupBy { candle -> instrumentKey(candle) }.forEach { (key, rows) ->
            daysOf(rows).forEach { day -> replay(key, day) }
        }
    }

    fun decide(series: List<Candle>): StackVote {
        observe(series)
        val readings = experts.map { expert -> expert.read(series) }
        if (readings.none { it.ready }) {
            return StackVote(
                signal = Signal.HOLD,
                confidence = 0.0,
                warmup = true,
                reason = "прогрев: ни одна модель не набрала минимум свечей",
                votes = voteLabels(readings, emptyMap(), emptyMap()),
                stop = null,
                target = null
            )
        }
        val grouped = readings.groupBy { reading -> campOf(reading.name) }
        val current = grouped.mapValues { (_, members) -> campVote(members) }
        val results = journal[instrumentKey(series.last())].orEmpty()
        val admitted = current.keys.filter { camp -> profitable(results[camp].orEmpty()) }.toSet()
        var buyVotes = 0
        var sellVotes = 0
        current.forEach { (camp, vote) ->
            if (camp !in admitted) {
                return@forEach
            }
            when (vote.signal) {
                Signal.BUY -> buyVotes += 1
                Signal.SELL -> sellVotes += 1
                Signal.HOLD -> Unit
            }
        }
        val voting = buyVotes + sellVotes
        val signal = when {
            buyVotes >= minCamps && buyVotes > sellVotes && buyVotes.toDouble() / voting >= threshold -> Signal.BUY
            sellVotes >= minCamps && sellVotes > buyVotes && sellVotes.toDouble() / voting >= threshold -> Signal.SELL
            else -> Signal.HOLD
        }
        val confidence = when (signal) {
            Signal.BUY -> buyVotes.toDouble() / voting
            Signal.SELL -> sellVotes.toDouble() / voting
            Signal.HOLD -> 0.0
        }
        val winningCamps = current.filter { (camp, vote) -> camp in admitted && vote.signal == signal }.keys
        val levels = if (signal == Signal.HOLD) {
            null
        } else {
            levels(
                readings.filter { reading -> campOf(reading.name) in winningCamps },
                signal
            )
        }
        val weights = current.mapValues { (camp, _) -> if (camp in admitted) 1.0 else 0.0 }
        val directedCamps = current.values.count { vote -> vote.signal != Signal.HOLD }
        val admittedDirected = admitted.count { camp -> current[camp]?.signal != Signal.HOLD }
        val expertDirected = readings.any { reading -> reading.ready && reading.signal != Signal.HOLD }
        val reason = when {
            signal != Signal.HOLD -> "стек ${signal.name}, доля согласных лагерей ${format(confidence)}"
            directedCamps > 0 && admittedDirected == 0 ->
                "правильность выхода с учётом комиссии ещё не допускает голос"
            admittedDirected == 1 -> "одного допущенного лагеря недостаточно"
            admittedDirected >= 2 -> "модели не дали перевеса"
            expertDirected -> "внутри лагеря нет двух согласных правил"
            else -> "модели не дали перевеса"
        }
        return StackVote(
            signal = signal,
            confidence = confidence.coerceIn(0.0, 1.0),
            warmup = false,
            reason = reason,
            votes = voteLabels(readings, weights, current.mapValues { (_, vote) -> vote.signal }),
            stop = levels?.stop,
            target = levels?.target
        )
    }

    /**
     * Бумажная одна позиция каждого лагеря внутри одного торгового дня.
     * Выход наступает по стопу, тейку, горизонту или фазе сессии, а в журнал пишется close этой свечи.
     * Вход на последней свече дня в оценку не входит. Уже записанный выход второй раз не добавляется.
     */
    private fun replay(key: String, day: List<Candle>) {
        val open = mutableMapOf<String, Paper>()
        for (index in day.indices) {
            val prefix = day.subList(0, index + 1)
            val votes = experts.map { expert -> expert.read(prefix) }
                .groupBy { reading -> campOf(reading.name) }
                .mapValues { (_, members) -> campVote(members) }
            val candle = day[index]
            votes.forEach { (camp, vote) ->
                val position = open[camp]
                if (position != null && exited(candle, position, index - position.entryIndex)) {
                    remember(key, camp, position, candle.close)
                    open.remove(camp)
                }
                val closedOnThisBar = position != null && open[camp] == null
                if (open[camp] == null && !closedOnThisBar && index < day.lastIndex && vote.signal != Signal.HOLD) {
                    open[camp] = Paper(
                        entryIndex = index,
                        entrySequence = candle.sequenceNumber,
                        tradingDate = candle.tradingDate.orEmpty(),
                        entry = candle.close,
                        buy = vote.signal == Signal.BUY,
                        stop = vote.stop,
                        target = vote.target
                    )
                }
            }
        }
    }

    private fun remember(key: String, camp: String, position: Paper, exit: Double) {
        val exitId = "$camp|${position.tradingDate}|${position.entrySequence}"
        val seen = seenExits.getOrPut(key) { mutableSetOf() }
        if (!seen.add(exitId)) {
            return
        }
        val rows = journal.getOrPut(key) { mutableMapOf() }.getOrPut(camp) { ArrayDeque() }
        val pnl = result(position, exit)
        rows.addLast(pnl)
        while (rows.size > scoreWindow) {
            rows.removeFirst()
        }
        val side = if (position.buy) SIDE_BUY else SIDE_SELL
        val sideRows = sideJournal.getOrPut(key) { mutableMapOf() }
            .getOrPut(camp) { mutableMapOf() }
            .getOrPut(side) { ArrayDeque() }
        sideRows.addLast(pnl)
        while (sideRows.size > scoreWindow) {
            sideRows.removeFirst()
        }
    }

    private fun profitable(pnls: List<Double>): Boolean {
        val recent = pnls.takeLast(scoreWindow)
        if (recent.size < minResolved || recent.isEmpty()) {
            return false
        }
        val withoutBest = recent.toMutableList()
        withoutBest.remove(withoutBest.max())
        return withoutBest.isNotEmpty() && withoutBest.average() > 0.0
    }

    private fun daysOf(rows: List<Candle>): List<List<Candle>> {
        if (rows.isEmpty()) {
            return emptyList()
        }
        val days = mutableListOf<MutableList<Candle>>()
        var current = mutableListOf(rows.first())
        for (candle in rows.drop(1)) {
            if (candle.tradingDate != current.last().tradingDate) {
                days += current
                current = mutableListOf()
            }
            current += candle
        }
        days += current
        return days
    }

    private fun instrumentKey(candle: Candle): String {
        return "${candle.runId}|${candle.instrument.key}"
    }

    private fun campVote(members: List<ExpertReading>): CampVote {
        val active = members.filter { reading -> reading.ready && reading.signal != Signal.HOLD }
        val buy = active.count { reading -> reading.signal == Signal.BUY }
        val sell = active.count { reading -> reading.signal == Signal.SELL }
        val signal = when {
            buy >= MIN_RULES && buy > sell -> Signal.BUY
            sell >= MIN_RULES && sell > buy -> Signal.SELL
            else -> Signal.HOLD
        }
        val priced = levels(active, signal)
        return CampVote(signal = signal, stop = priced?.stop, target = priced?.target)
    }

    private fun levels(members: List<ExpertReading>, signal: Signal): ExpertReading? {
        val priced = members.filter { reading ->
            reading.signal == signal && reading.stop != null && reading.target != null &&
                if (signal == Signal.BUY) reading.stop < reading.target else reading.target < reading.stop
        }
        return if (signal == Signal.BUY) {
            priced.maxByOrNull { reading -> reading.stop ?: Double.NEGATIVE_INFINITY }
        } else {
            priced.minByOrNull { reading -> reading.stop ?: Double.POSITIVE_INFINITY }
        }
    }

    private fun exited(candle: Candle, position: Paper, barsHeld: Int): Boolean {
        val session = candle.sessionPhase?.trim().orEmpty()
        if (session == SESSION_FLATTEN || session == SESSION_OUTSIDE) {
            return true
        }
        val stop = position.stop
        val target = position.target
        val barrier = if (position.buy) {
            (stop != null && candle.low <= stop) || (target != null && candle.high >= target)
        } else {
            (stop != null && candle.high >= stop) || (target != null && candle.low <= target)
        }
        return barrier || barsHeld >= horizon
    }

    private fun result(position: Paper, exit: Double): Double {
        val move = if (position.buy) exit - position.entry else position.entry - exit
        return move - roundTripCost * position.entry
    }

    private fun campOf(name: String): String {
        return when (name) {
            RsiExpert.NAME, VwapExpert.NAME, CandlestickExpert.NAME, LiquidityExpert.NAME -> CAMP_REVERSION
            TrendExpert.NAME, HigherTimeframeExpert.NAME, ThreeSoldiersExpert.NAME -> CAMP_CONTINUATION
            BollingerSqueezeExpert.NAME, RangeBreakExpert.NAME -> CAMP_BREAKOUT
            else -> name
        }
    }

    private fun voteLabels(
        readings: List<ExpertReading>,
        weights: Map<String, Double>,
        signals: Map<String, Signal>
    ): Map<String, String> {
        val experts = readings.associate { reading ->
            val shown = if (!reading.ready) "warmup" else reading.signal.name
            reading.name to shown
        }
        val camps = signals.map { (camp, signal) ->
            "camp-$camp" to "${signal.name}:${format(weights[camp] ?: 0.0)}"
        }.toMap()
        return experts + camps
    }

    fun exportJournals(): Map<String, Map<String, List<Double>>> {
        return journal.mapValues { (_, camps) ->
            camps.mapValues { (_, rows) -> rows.toList() }
        }
    }

    fun exportSideJournals(): Map<String, Map<String, Map<String, List<Double>>>> {
        return sideJournal.mapValues { (_, camps) ->
            camps.mapValues { (_, sides) ->
                sides.mapValues { (_, rows) -> rows.toList() }
            }
        }
    }

    fun exportExits(): Map<String, Set<String>> {
        return seenExits.mapValues { (_, ids) -> ids.toSet() }
    }

    fun restore(journals: Map<String, Map<String, List<Double>>>, exits: Map<String, Set<String>>) {
        journal.clear()
        sideJournal.clear()
        journals.forEach { (instrument, camps) ->
            journal[instrument] = camps.mapValuesTo(mutableMapOf()) { (_, rows) -> ArrayDeque(rows) }
        }
        seenExits.clear()
        exits.forEach { (instrument, ids) ->
            seenExits[instrument] = ids.toMutableSet()
        }
    }

    private fun format(value: Double): String {
        return String.format(Locale.US, "%.2f", value)
    }

    private data class Paper(
        val entryIndex: Int,
        val entrySequence: Long,
        val tradingDate: String,
        val entry: Double,
        val buy: Boolean,
        val stop: Double?,
        val target: Double?
    )

    private data class CampVote(
        val signal: Signal,
        val stop: Double?,
        val target: Double?
    )

    companion object {
        const val CAMP_REVERSION: String = "reversion"
        const val CAMP_CONTINUATION: String = "continuation"
        const val CAMP_BREAKOUT: String = "breakout"
        const val SIDE_BUY: String = "buy"
        const val SIDE_SELL: String = "sell"
        private const val MIN_RULES: Int = 2
        const val MIN_CAMPS: Int = 2
        private const val SESSION_FLATTEN: String = "FLATTEN"
        private const val SESSION_OUTSIDE: String = "OUTSIDE_MAIN_SESSION"
    }
}

data class StackVote(
    val signal: Signal,
    val confidence: Double,
    val warmup: Boolean,
    val reason: String,
    val votes: Map<String, String>,
    val stop: Double?,
    val target: Double?
)
