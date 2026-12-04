---
title: "Результат рекомендации и портфель"
slug: recommendation-result
chapter: 9
summary: "Фактическое исполнение, состояние портфеля и ограничения текущего протокола ответов."
source: https://omsu.7bits.it/
section: Документация
updated_at: 2026-10-14T13:26:21.217671Z
---

# Глава 9. Результат рекомендации и портфель

Фактическое исполнение, состояние портфеля и ограничения текущего протокола ответов.

## Фактический результат

Тема и тип: `strategy.recommendation.result`. Читайте только собственные сообщения по `accountId` и `strategyId`, связывайте их с `recommendationId` отправленного решения.

В текущей реализации обычный результат публикуется для рекомендации, включенной в закрываемое окно. Его `recommendationStatus` равен `ACCEPTED`. Для неизвестного ключа, опоздания, повтора и неправильного сообщения отдельный ответ `REJECTED`, `LATE`, `DUPLICATE` или `INVALID` не гарантирован. Эти статусы из старой документации нельзя использовать как обещанный протокол ответов.

Принятие рекомендации и исполнение сделки различаются. Принятый `HOLD` пропускает торговую операцию, принятый `BUY` может быть запрещен ограничениями портфеля.

## Пример

Ниже `payload` внутри общей обертки. При цене 281,40, лоте 10 и комиссии 0,1% покупаются 10 бумаг на 2814,00 с комиссией 2,814.

```json
{
  "recommendationId": "recommendation-example-51",
  "decisionId": "decision-example",
  "sourceEventId": "candle-example-51",
  "runId": "run-example",
  "strategyId": "hold-ivanov",
  "accountId": "ivanov-ii",
  "portfolioId": "ivanov-ii",
  "groupId": "group-1",
  "instrument": "SBER",
  "sequenceNumber": 51,
  "recommendationStatus": "ACCEPTED",
  "statusReason": "Recommendation was included in the consensus window.",
  "accountSignal": "BUY",
  "accountExecution": {
    "executionId": "execution-example",
    "side": "BUY",
    "quantity": 10,
    "price": "281.40",
    "commission": "2.814000",
    "status": "EXECUTED",
    "reason": "Executed"
  },
  "accountPortfolio": {
    "cash": "97183.186000",
    "positionQuantity": 10,
    "averagePrice": "281.40",
    "totalValue": "99997.186000",
    "realizedPnl": "0.00",
    "unrealizedPnl": "0.00"
  },
  "groupDecision": {
    "decision": "BUY",
    "quantity": 1,
    "acceptedRecommendations": 2,
    "receivedRecommendations": 2
  }
}
```

## Идентификация и решение

| Поле | Смысл |
|---|---|
| `recommendationId` | Связывает результат с вашим решением |
| `decisionId` | Идентификатор группового решения |
| `sourceEventId`, `runId`, `instrument`, `sequenceNumber` | Исходная свеча и срез |
| `accountId`, `strategyId`, `groupId` | Адресат и его учебная группа |
| `portfolioId` | Портфель, который обработала платформа; для обычной регистрации совпадает с `accountId` |
| `recommendationStatus` | В обычных текущих результатах `ACCEPTED` |
| `statusReason` | Пояснение принятия |
| `accountSignal` | Ваш `BUY`, `SELL` или `HOLD` |

## `accountExecution`

| Поле | Смысл |
|---|---|
| `executionId` | Идентификатор результата операции |
| `side` | Направление операции |
| `quantity` | Фактически исполненные бумаги, не лоты |
| `price` | Цена одной бумаги, десятичная строка |
| `commission` | Комиссия этой операции, десятичная строка; списание определяйте по исполненной операции |
| `status` | `EXECUTED`, `REJECTED` или `SKIPPED` |
| `reason` | Причина исполнения, отказа или пропуска |

Не считайте расчетную комиссию отказанной операции реальным списанием: смотрите статус и состояние портфеля. `quantity` при отказе или пропуске может быть 0.

## `accountPortfolio`

| Поле | Смысл |
|---|---|
| `cash` | Свободные деньги всего портфеля |
| `positionQuantity` | Позиция только по `instrument` данного результата: положительная длинная, отрицательная короткая |
| `averagePrice` | Средняя цена позиции этого инструмента |
| `totalValue` | Стоимость всего портфеля с учетом всех инструментов |
| `realizedPnl` | Реализованный результат портфеля |
| `unrealizedPnl` | Текущий результат открытых позиций |

Деньги и результаты передаются строками. Храните позиции отдельно по тикеру. Старый результат нельзя безусловно применять поверх более нового состояния; учитывайте порядок по инструменту и идентичность события.

## `groupDecision`

| Поле | Смысл |
|---|---|
| `decision` | Сигнал консенсуса группы |
| `quantity` | Количество лотов группового решения |
| `acceptedRecommendations` | Число рекомендаций в обработанном окне |
| `receivedRecommendations` | В текущем пути равно числу принятых; это не счетчик всех опоздавших и отклоненных сообщений |

## Обновление собственного состояния

Применяйте результат один раз по `eventId` или `executionId`, сохраняйте связь с рекомендацией. Учитывайте только фактически выполненные сделки. Потеря ответа означает неизвестный результат, а не разрешение повторить торговое решение с новым идентификатором.
