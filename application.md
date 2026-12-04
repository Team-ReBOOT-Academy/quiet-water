quiet-water/
├── docs/
│   └── project-description.md
├── README.md
├── .env.example
├── .gitignore
├── build.gradle.kts
├── settings.gradle.kts
├── gradle/wrapper/
├── src/main/kotlin/ru/omsu/quietwater/
│   ├── QuietWaterApplication.kt          ← main, composition root
│   ├── api/                              ← входящий HTTP
│   │   ├── health/
│   │   │   └── HealthRoutes.kt
│   │   └── dto/
│   │       └── HealthResponse.kt
│   ├── application/                      ← сценарии (use cases)
│   │   ├── health/
│   │   │   └── GetHealthStatus.kt
│   │   ├── candle/
│   │   │   └── ProcessClosedCandle.kt
│   │   └── port/                         ← контракты, без реализаций
│   │       ├── inbound/
│   │       │   └── CandleListener.kt
│   │       └── outbound/
│   │           ├── RecommendationPublisher.kt
│   │           ├── InstrumentWindowStore.kt
│   │           └── HealthProbe.kt
│   ├── domain/                           ← ядро, без фреймворков
│   │   ├── candle/
│   │   │   ├── Candle.kt
│   │   │   └── Instrument.kt
│   │   ├── signal/
│   │   │   └── Signal.kt                 ← BUY / SELL / HOLD
│   │   ├── recommendation/
│   │   │   └── Recommendation.kt
│   │   ├── strategy/
│   │   │   └── StackedIntradayStrategy.kt ← публикуемый стек, одна позиция
│   │   ├── expert/                       ← стек трёх лагерей, один голос на лагерь
│   │   │   ├── ModelStack.kt             ← два правила на сторону, два лагеря на сделку
│   │   │   ├── RsiExpert.kt              ← возврат
│   │   │   ├── VwapExpert.kt             ← возврат
│   │   │   ├── CandlestickExpert.kt      ← возврат, только с объёмом выше среднего
│   │   │   ├── LiquidityExpert.kt        ← возврат, ложный пробой
│   │   │   ├── TrendExpert.kt            ← продолжение, EMA/Боллинджер или MACD
│   │   │   ├── HigherTimeframeExpert.kt  ← продолжение, старший интервал
│   │   │   ├── ThreeSoldiersExpert.kt    ← продолжение
│   │   │   ├── BollingerSqueezeExpert.kt ← пробой
│   │   │   └── RangeBreakExpert.kt       ← пробой, импульс из диапазона
│   │   └── walkforward/                  ← старая политика, в публикацию не входит
│   ├── adapter/                          ← реализации портов
│   │   ├── kafka/
│   │   │   ├── inbound/
│   │   │   │   └── KafkaCandleListener.kt
│   │   │   ├── outbound/
│   │   │   │   └── KafkaRecommendationPublisher.kt
│   │   │   └── dto/                      ← JSON-обёртка стенда
│   │       │   ├── EventEnvelopeDto.kt
│   │       │   ├── CandlePayloadDto.kt
│   │       │   └── RecommendationPayloadDto.kt
│   │   ├── persistence/
│   │   │   ├── InMemoryInstrumentWindowStore.kt
│   │   │   ├── DatabaseRuntime.kt        ← Hikari и Flyway, если задан JDBC
│   │   │   └── PostgresRunState.kt       ← свечи, позиция, журнал, outbox
│   │   ├── health/
│   │   │   ├── KafkaHealthProbe.kt
│   │   │   └── CompositeHealthProbe.kt
│   │   └── config/
│   │       └── EnvConfig.kt
│   └── data/                             ← пустой пакет, снимок в adapter/persistence
├── src/main/resources/
│   ├── application.conf
│   └── logback.xml
└── src/test/kotlin/ru/omsu/quietwater/
    ├── domain/                           ← стек лагерей, без Ktor
    ├── application/
    └── api/                              ← Ktor test host для /health