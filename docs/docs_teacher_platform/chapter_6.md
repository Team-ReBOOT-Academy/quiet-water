---
title: "Регистрация и сигнал состояния"
slug: registration-and-heartbeat
chapter: 6
summary: "Поля регистрации, создание группы и портфеля, подтверждение и сигнал работоспособности."
source: https://omsu.7bits.it/
section: Документация
updated_at: 2026-10-27T05:59:44.235355Z
---

# Глава 6. Регистрация и сигнал состояния

Поля регистрации, создание группы и портфеля, подтверждение и сигнал работоспособности.

## Запрос регистрации

Тема и тип: `account.registration.request`. Подписку на ответы нужно активировать до отправки запроса.

```json
{
  "eventId": "registration-request-example",
  "eventType": "account.registration.request",
  "schemaVersion": "1.0",
  "occurredAt": "2026-10-14T07:55:00Z",
  "correlationId": "registration-ivanov-1",
  "causationId": null,
  "producer": "strategy-ivanov",
  "payload": {
    "secretKey": "EXAMPLE-NOT-A-REAL-KEY",
    "accountId": "ivanov-ii",
    "accountName": "Иванов Иван",
    "groupId": "group-1",
    "strategyId": "hold-ivanov",
    "strategyName": "Учебная заглушка HOLD",
    "serviceName": "strategy-ivanov",
    "description": "Проверка подключения и обмена сообщениями."
  }
}
```

| Поле `payload` | Тип | Смысл |
|---|---|---|
| `secretKey` | Строка | Ключ выданной пары, совпадающий с логином Kafka. Секрет пары сюда не передается |
| `accountId` | Строка | Уникальный стабильный идентификатор аккаунта |
| `accountName` | Строка | Имя в интерфейсе |
| `groupId` | Строка | Учебная группа, не техническая группа Kafka |
| `strategyId` | Строка | Стабильный идентификатор стратегии |
| `strategyName` | Строка | Название стратегии |
| `serviceName` | Строка | Имя сервиса, совпадающее с `producer` |
| `description` | Строка, необязательно | Краткое описание |

Все остальные поля обязательны. При перезапуске сохраняйте `accountId`, `groupId`, `strategyId` и `serviceName`.

Если ключ известен, платформа создает учебную группу, если ее еще нет, сохраняет регистрацию и создает портфель по умолчанию при его отсутствии. Начальный капитал и тема портфеля берутся из настроек преподавателя. Параметры портфеля в обычной студенческой регистрации не передаются.

Если портфель уже существует, повторная регистрация не является новым пополнением. Если тема по умолчанию не настроена, регистрация может завершиться ошибкой обработки без успешного ответа: обратитесь к преподавателю.

## Результат регистрации

Тема и тип: `account.registration.result`. Обертка результата содержит `causationId` запроса и его `correlationId`.

```json
{
  "secretKey": "EXAMPLE-NOT-A-REAL-KEY",
  "accountId": "ivanov-ii",
  "groupId": "group-1",
  "strategyId": "hold-ivanov",
  "serviceName": "strategy-ivanov",
  "status": "REGISTERED",
  "reason": "Account service has been registered."
}
```

Выше показан только `payload`, он находится внутри общей обертки.

| Поле | Смысл |
|---|---|
| `secretKey` | Ключ из запроса; не выводить в журнал |
| `accountId`, `groupId`, `strategyId`, `serviceName` | Данные зарегистрированного сервиса |
| `status` | `REGISTERED` или `REJECTED` |
| `reason` | Причина результата; текущий сервер может передавать текст на английском |

Не обрабатывайте чужие ответы. Проверяйте идентификатор запроса и собственные идентификаторы. Не полагайтесь на содержание `reason` как на машинный код.

## Сигнал состояния

Тема и тип: `account.service.heartbeat`. Отправляется после регистрации примерно раз в 5 секунд независимо от наличия активного запуска.

```json
{
  "secretKey": "EXAMPLE-NOT-A-REAL-KEY",
  "accountId": "ivanov-ii",
  "groupId": "group-1",
  "strategyId": "hold-ivanov",
  "serviceName": "strategy-ivanov",
  "instanceId": "process-unique-id",
  "status": "UP",
  "startedAt": "2026-10-14T07:55:00Z",
  "sentAt": "2026-10-14T07:55:05Z",
  "processedCandles": 0,
  "publishedRecommendations": 0,
  "lastProcessedSequenceNumber": null,
  "metadata": {"appVersion": "1.0.0"}
}
```

Это `payload` внутри общей обертки с новым `eventId` и `eventType = account.service.heartbeat`.

| Поле | Тип | Смысл |
|---|---|---|
| `secretKey`, `accountId`, `groupId`, `strategyId`, `serviceName` | Строки | Совпадают с успешной регистрацией |
| `instanceId` | Строка | Идентификатор процесса; новый при новом старте |
| `status` | Строка | Обычно `UP`; частичную готовность подробно описывайте через `/health` |
| `startedAt` | Время UTC | Начало текущего процесса |
| `sentAt` | Время UTC | Отправка текущего сигнала |
| `processedCandles` | Целое число | Обработано свечей с начала процесса |
| `publishedRecommendations` | Целое число | Подтверждено публикаций рекомендаций |
| `lastProcessedSequenceNumber` | Целое число или `null` | Номер последнего обработанного среза; не суммарное количество свечей |
| `metadata` | Объект, необязательно | Версия и несекретные сведения |

Платформа проверяет данные регистрации перед учетом сигнала. `ONLINE`, `STALE` и `OFFLINE` отражают давность его получения. `ONLINE` не доказывает, что стратегия успевает торговать: для этого смотрите рекомендации, обработку и результаты.
