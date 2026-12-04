# Схема компонентов

Рядом с [контекстной схемой](context-diagram.md).
Здесь процесс `quiet-water` и темы, с которыми говорит его клиент. Люди и преподавательская платформа на эту схему не входят.

Окно свечей и расчёт стека живут в процессе. Если задана строка JDBC, Postgres хранит свечи, позицию, журнал лагерей и неподтверждённые рекомендации. Публикуемый сигнал — `stacked-intraday`: `BUY` или `SELL` только при двух согласных допущенных лагерях, иначе `HOLD`.

```mermaid
flowchart TB
  subgraph broker ["Брокер сообщений"]
    direction LR
    topicCandle["Тема свечей<br/>KAFKA_TOPIC"]
    topicReg["Тема запроса<br/>account.registration.request"]
    topicResult["Тема ответа<br/>account.registration.result"]
    topicRec["Тема рекомендации<br/>strategy.recommendation.created"]
  end

  subgraph service ["Сервис quiet-water"]
    direction TB

    subgraph configLayer ["Конфигурация"]
      env[".env и application.conf"]
    end

    subgraph msg ["Клиент брокера"]
      direction LR
      props["Свойства соединения<br/>SASL_SSL, SCRAM-SHA-256"]
      consumer["Слушатель входящих"]
      producer["Отправитель исходящих"]
    end

    subgraph http ["HTTP"]
      route["GET /health"]
    end

    subgraph biz ["Бизнес-логика"]
      direction LR
      dedup["Дедупликация<br/>по eventId"]
      reg["Сессия регистрации"]
      candle["Обработка свечи<br/>стек трёх лагерей"]
    end

    subgraph memory ["Память процесса"]
      window["Окно свечей по инструменту"]
      journal["Позиция и журнал лагерей"]
    end

    db["Postgres<br/>если задан JDBC"]
  end

  env -->|"параметры и секреты"| props
  props --> consumer
  props --> producer

  topicCandle -->|"market.candle.closed"| consumer
  topicResult -->|"account.registration.result"| consumer
  producer -->|"account.registration.request"| topicReg
  producer -->|"strategy.recommendation.created"| topicRec

  consumer -->|"входящая свеча"| dedup
  consumer -->|"ответ регистрации"| reg
  consumer -->|"состояние связи"| route
  dedup -->|"новое событие"| candle
  reg -->|"можно ли публиковать"| candle
  reg -->|"запрос регистрации"| producer
  candle -->|"готовая рекомендация"| producer
  candle -->|"история свечей"| window
  candle --> journal
  journal -.->|"снимок и восстановление"| db
```

| Слой | Что делает |
|---|---|
| Конфигурация | Собирает адрес брокера, темы, `group.id`, ключ и пороги из `.env`, окружения и `application.conf`. Секретов в Git нет |
| Клиент брокера | Слушает свечи и ответ регистрации, публикует запрос и рекомендацию. Обрыв соединения поднимает клиента снова и не останавливает процесс |
| Тема регистрации | Запрос публикуется в `account.registration.request`. Ответ читается из `account.registration.result` со статусом `REGISTERED` или `REJECTED` |
| Тема свечей | Имя задаёт преподаватель через `KAFKA_TOPIC`. Событие — `market.candle.closed`, инструмент — объект с `ticker` |
| Тема рекомендации | Событие и тема по умолчанию — `strategy.recommendation.created`. `KAFKA_OUTBOUND_TOPIC` подменяет только имя темы |
| Дедупликация | Повтор того же `eventId` вторую обработку не запускает |
| Сессия регистрации | Пока ответа нет, свечи копятся. После принятия уходит рекомендация. Отказ фиксирует причину и публикацию запрещает |
| Обработка свечи | Кладёт свечу в окно и собирает одну рекомендацию стека. Неполная свеча до окна не доходит |
| Память | Окно, одна позиция и журнал выходов лагерей. При заданном JDBC тот же снимок пишется в Postgres и читается при старте |
| GET /health | Без авторизации отдаёт `status`, `service`, `version` и `components`: связь с брокером и состояние базы |
