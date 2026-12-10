# Диаграмма последовательности

Рядом со [сценариями](use-cases.md).
Наблюдатель смотрит HTTP. Регистрация и свеча идут через брокер. Ветви `alt` — альтернативы сценария.

## UC-1. Проверка живучести

```mermaid
sequenceDiagram
    actor Observer as Студент или преподаватель
    participant Service as quiet-water

    Observer->>Service: GET / или GET /health
    Service->>Service: состояние kafka и database
    alt kafka UP и database UP
        Service-->>Observer: HTTP 200, status UP, service quiet-water, version 1.0.0
    else нет адреса брокера
        Service-->>Observer: HTTP 200, status DEGRADED, kafka DOWN, broker is not configured
    else брокер задан, соединения ещё нет
        Service-->>Observer: HTTP 200, status DEGRADED, kafka DOWN, broker is temporarily unavailable
    else нет строки JDBC
        Service-->>Observer: HTTP 200, status DEGRADED, database DOWN, database is not configured
    end
    Note over Service: недоступный брокер процесс не завершает
```

Общий статус `UP`, только когда оба компонента `UP`. Несколько компонентов могут быть `DOWN` одновременно.

## UC-2 … UC-5. Регистрация и свеча

```mermaid
sequenceDiagram
    autonumber
    participant Service as quiet-water
    participant Broker as Брокер
    participant Platform as Платформа

    Note over Service, Platform: UC-2. Регистрация
    Service->>Broker: потребитель и производитель подключены
    Service->>Broker: account.registration.request
    Note over Service: registration.request
    Broker->>Platform: запрос регистрации

    opt свеча пришла, пока ответа ещё нет
        Platform->>Broker: market.candle.closed
        Broker->>Service: запись темы KAFKA_TOPIC
        alt обёртка и payload полные, eventId новый
            Service->>Service: свеча копится
            Note over Service: candle.received
        else нет обязательного поля или JSON нечитаем
            Service->>Service: смещение фиксируется, чтение продолжается
            Note over Service: message.skipped
        else тип события другой
            Note over Service: event.ignored
        else та же eventId уже была
            Note over Service: вторая рекомендация не создаётся
        end
    end

    Platform->>Broker: account.registration.result
    Broker->>Service: account.registration.result
    alt REGISTERED и ответ наш
        Service->>Service: сохранить accountId и groupId, разрешить публикацию
        Note over Service: registration.accepted
        Service->>Broker: strategy.recommendation.created на каждую накопленную свечу
        Broker->>Platform: рекомендация
        Note over Service: recommendation.published
    else REJECTED
        Service->>Service: причина в журнал, накопленные свечи не публикуются
        Note over Service: registration.rejected
    else чужой ответ
        Note over Service: ответ игнорируется
    else обрыв брокера
        Service->>Broker: запрос повторяется, процесс жив
    end

    Note over Service, Platform: UC-3, UC-4, UC-5. Следующая свеча
    Platform->>Broker: market.candle.closed
    Broker->>Service: запись темы KAFKA_TOPIC
    alt регистрация принята, свеча полная, eventId новый
        Service->>Service: один вызов стека stacked-intraday
        Note over Service: candle.received
        alt лагеря не допущены или не согласны
            Service->>Broker: strategy.recommendation.created, signal HOLD
            Broker->>Platform: рекомендация
            Note over Service: recommendation.published
        else два допущенных лагеря согласны
            Service->>Broker: strategy.recommendation.created, signal стороны, suggestedQuantity 1
            Broker->>Platform: рекомендация
            Note over Service: recommendation.published
        else закрытие по стопу, тейку, горизонту M или фазе сессии
            Service->>Broker: strategy.recommendation.created, positionEffect CLOSE
            Broker->>Platform: рекомендация
            Note over Service: recommendation.published
        else брокер недоступен во время отправки
            Note over Service: процесс жив, HTTP 200, broker is temporarily unavailable
            Service->>Broker: соединение поднимается снова
        end
    else повтор той же eventId
        Note over Service: вторая рекомендация не создаётся
    else нет обязательного поля или JSON нечитаем
        Service->>Service: смещение фиксируется, чтение продолжается
        Note over Service: message.skipped, рекомендации нет
    else тип события другой
        Note over Service: event.ignored, рекомендации нет
    else регистрация отклонена
        Note over Service: recommendation.withheld, HTTP health 200
    else регистрация ещё не принята
        Service->>Service: свеча копится
        Note over Service: candle.received
    end
```

| Сценарий | Ход на схеме |
|---|---|
| UC-2 | Запрос в тему `account.registration.request`. Ответ из `account.registration.result`: `REGISTERED`, `REJECTED`, чужой ответ или повтор после обрыва |
| UC-3 | После `REGISTERED` на свечу уходит одно `strategy.recommendation.created`. Пока лагеря не согласны, `signal=HOLD`. Иначе сторона лагерей и `suggestedQuantity=1`. Закрытие несёт `positionEffect=CLOSE` |
| UC-4 | Неполная свеча и нечитаемый JSON дают `message.skipped` до окна и до публикации. Чужой тип игнорируется. Смещение фиксируется |
| UC-5 | До `REGISTERED` свеча копится. После `REJECTED` публикации нет, в журнале `recommendation.withheld`. Обрыв при отправке процесс не останавливает |

В теле запроса: `accountId`, `accountName`, `groupId`, `strategyId`, `strategyName`, `serviceName`, `secretKey`. Секрет брокера и `secretKey` в журнал не попадают.

Рекомендация связана со свечой полями `sourceEventId`, `correlationId`, `causationId`, `runId`, `sequenceNumber`. В теле также `strategyId`, `accountId`, `groupId`, `dataQuality`, `reason`, `processingTimeMs` и `metadata`. Имя стратегии — `stacked-intraday`.
