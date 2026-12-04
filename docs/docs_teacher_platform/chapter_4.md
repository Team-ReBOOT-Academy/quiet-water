---
title: "Подключение к защищенной Kafka"
slug: kafka-connection
chapter: 4
summary: "Рабочий адрес, авторизация, группы потребителей, фрагменты Java и пример Python."
source: https://omsu.7bits.it/
section: Документация
updated_at: 2026-10-27T05:59:44.235355Z
---

# Глава 4. Подключение к защищенной Kafka

Рабочий адрес, авторизация, группы потребителей, фрагменты Java и пример Python.

## Рабочий адрес

```text
bootstrap.servers=omsu.7bits.it:9094
security.protocol=SASL_SSL
sasl.mechanism=SCRAM-SHA-256
```

Внешний доступ проверен 14 октября 2026 года: TLS и авторизованное получение метаданных работают. Учебный стенд использует именно `SCRAM-SHA-256`, а не `SCRAM-SHA-512` из старой версии инструкции.

Тема не является отдельным сервером. Все темы используют один адрес и порт. HTTP Basic Auth сайта не применяется к Kafka. Kafka использует свой логин, пароль и шифрованное соединение.

Внутренние адреса вроде `redpanda:9092` нужны платформе, но недоступны с компьютера студента. На сервере самой платформы используется внутренний адрес: обратное соединение через публичный адрес зависит от настроек сетевого шлюза.

## Настройки клиента

| Параметр | Значение или назначение |
|---|---|
| `bootstrap.servers` | `omsu.7bits.it:9094` |
| `security.protocol` | `SASL_SSL`: шифрование плюс проверка пользователя |
| `sasl.mechanism` | `SCRAM-SHA-256` |
| `sasl.username`, `sasl.password` | Ключ платформы и отдельный секрет этой пары соответственно |
| `group.id` | Уникальное имя группы получателей именно вашего сервиса |
| `auto.offset.reset` | `earliest` для чтения сохранившейся истории при отсутствии позиции |
| `enable.auto.commit` | В надежном сервисе `false`, подтверждение после успешной обработки |

Проверка TLS-сертификата и имени сервера должна оставаться включенной. Сертификат сервера соответствует `omsu.7bits.it`. Обычно достаточно системного набора доверенных сертификатов. Если библиотека не находит его, настройте доверенный набор, а не отключайте проверку.

У Java-клиента SASL задается, например, так. Логин и пароль подставляются из защищенной конфигурации:

```properties
bootstrap.servers=omsu.7bits.it:9094
security.protocol=SASL_SSL
sasl.mechanism=SCRAM-SHA-256
sasl.jaas.config=org.apache.kafka.common.security.scram.ScramLoginModule required username="PLATFORM_KEY" password="KEY_SECRET";
group.id=candles-your-account
auto.offset.reset=earliest
enable.auto.commit=false
```

## Одна пара: ключ и секрет

Преподаватель выдает пару «ключ — секрет» и нажимает «Создать в Kafka». Ключ используется как логин Kafka, секрет — как пароль. Секрет не нужно добавлять в JSON, в `metadata` или в параметры регистрации платформы.

Поле `secretKey` сохранено для совместимости: теперь оно содержит ключ пары, а не ее секрет. Оно по-прежнему требуется в регистрации, сигнале состояния и каждой рекомендации. Отдельного логина Kafka преподаватель больше не выдает: он совпадает с ключом.

Создание пары и учетной записи в Kafka еще не создает аккаунт платформы, группу или портфель. Они появляются после успешного сообщения `account.registration.request`.

Текущие проверки платформы сопоставляют ключ и сведения о зарегистрированном сервисе. Они не проверяют секрет внутри сообщения и не связывают автоматически поле `secretKey` с пользователем соединения Kafka. Не считайте эти проверки защитой от намеренной подмены ключа другим авторизованным отправителем: изоляция отправителей правами брокера является отдельной задачей.

Пароли и ключи не размещаются в репозитории, `metadata`, снимках экрана и журналах. Примеры ниже используют только переменные окружения и вымышленные идентификаторы.

## Темы

| Тема | Действие сервиса | `eventType` |
|---|---|---|
| `account.registration.request` | Публиковать | `account.registration.request` |
| `account.registration.result` | Читать собственные ответы | `account.registration.result` |
| `account.service.heartbeat` | Публиковать | `account.service.heartbeat` |
| Выданная тема `CANDLE_TOPIC` | Читать | `market.candle.closed` |
| `strategy.recommendation.created` | Публиковать | `strategy.recommendation.created` |
| `strategy.recommendation.result` | Читать собственные ответы | `strategy.recommendation.result` |

Тема — маршрут доставки. `eventType` — тип JSON. Например, тема `market.candle.default` содержит события типа `market.candle.closed`.

## Учебная группа и группа Kafka

`groupId` в JSON обозначает учебную группу. `group.id` в настройках Kafka обозначает техническую группу получателей.

Два студента могут иметь одинаковый `groupId`, но им нужны разные `group.id`. Получатели одной группы Kafka делят разделы темы, поэтому при общем `group.id` студенты получат части потока вместо собственной полной копии.

Kafka автоматически координирует группу при подключении. Платформа не создает отдельную техническую группу во время регистрации аккаунта.

## Позиция чтения

`earliest` применяется, когда у группы нет действующей подтвержденной позиции. Оно означает самое раннее еще хранящееся сообщение, а не всю историю за все время существования платформы.

При прежнем `group.id` клиент продолжает с подтвержденной позиции. `latest` при новой группе начинает с конца. Это полезно для диагностики текущего потока, но не для полного воспроизведения истории стратегии.

Новый `group.id` не сбрасывает виртуальный портфель. Позднее чтение не пересчитывает прошлые закрытые окна. Для воспроизводимого повторного эксперимента преподаватель согласует запуск, состояние портфеля и состояние сервиса.

## Пример подключения на Java и других JVM-языках

Официальная библиотека `kafka-clients` используется из Java, Kotlin и Scala. Spring для подключения не требуется. Ниже только фрагменты работы с брокером; структуру приложения и обработчики студент проектирует самостоятельно.

Зависимость Maven:

```xml
<dependency>
  <groupId>org.apache.kafka</groupId>
  <artifactId>kafka-clients</artifactId>
  <version>4.1.2</version>
</dependency>
```

Для Gradle Kotlin DSL:

```kotlin
implementation("org.apache.kafka:kafka-clients:4.1.2")
```

### Общие настройки соединения

Логин и пароль передаются через `KAFKA_USERNAME` и `KAFKA_PASSWORD`. Фрагмент использует `java.util.Properties`, `java.util.Objects` и `java.util.function.Function`.

```java
String username = Objects.requireNonNull(System.getenv("KAFKA_USERNAME"), "Нужен KAFKA_USERNAME");
String password = Objects.requireNonNull(System.getenv("KAFKA_PASSWORD"), "Нужен KAFKA_PASSWORD");
Function<String, String> quoted = value ->
    "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";

Properties connection = new Properties();
connection.setProperty("bootstrap.servers", "omsu.7bits.it:9094");
connection.setProperty("security.protocol", "SASL_SSL");
connection.setProperty("sasl.mechanism", "SCRAM-SHA-256");
connection.setProperty("ssl.endpoint.identification.algorithm", "https");
connection.setProperty("sasl.jaas.config",
    "org.apache.kafka.common.security.scram.ScramLoginModule required "
        + "username=" + quoted.apply(username)
        + " password=" + quoted.apply(password) + ";");
```

Функция `quoted` экранирует кавычки и обратные слеши в учетных данных для строки JAAS. Проверка сертификата использует доверенное хранилище JVM, а `https` включает проверку имени сервера. Это значение настройки TLS, а не переключение Kafka на HTTP.

### Отправка сообщения

В следующем фрагменте `registrationJson` — сформированная вами JSON-строка из главы регистрации, а `serviceName` — имя вашего сервиса. Используются классы `KafkaProducer`, `ProducerRecord` и `StringSerializer` из библиотеки Kafka.

```java
Properties producerSettings = new Properties();
producerSettings.putAll(connection);
producerSettings.setProperty("key.serializer", StringSerializer.class.getName());
producerSettings.setProperty("value.serializer", StringSerializer.class.getName());
producerSettings.setProperty("acks", "all");

try (KafkaProducer<String, String> producer = new KafkaProducer<>(producerSettings)) {
    producer.send(new ProducerRecord<>(
        "account.registration.request", serviceName, registrationJson
    )).get(10, java.util.concurrent.TimeUnit.SECONDS);
}
```

Подтверждение `.get(...)` означает прием сообщения брокером, а не успешную регистрацию платформой. Ответ нужно прочитать отдельно из `account.registration.result`. В работающем сервисе отправитель создается при старте и используется повторно для многих сообщений.

### Чтение свечей

`candleTopic` — тема от преподавателя. Метод `processCandle` вы реализуете сами: разбираете JSON, рассчитываете ответ и надежно публикуете его. Пример использует `KafkaConsumer`, `StringDeserializer`, `TopicPartition`, `OffsetAndMetadata`, `Duration` и `Map`.

```java
Properties consumerSettings = new Properties();
consumerSettings.putAll(connection);
consumerSettings.setProperty("group.id", "candles-your-unique-account");
consumerSettings.setProperty("auto.offset.reset", "earliest");
consumerSettings.setProperty("enable.auto.commit", "false");
consumerSettings.setProperty("allow.auto.create.topics", "false");
consumerSettings.setProperty("key.deserializer", StringDeserializer.class.getName());
consumerSettings.setProperty("value.deserializer", StringDeserializer.class.getName());

try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(consumerSettings)) {
    consumer.subscribe(java.util.List.of(candleTopic));
    while (!Thread.currentThread().isInterrupted()) {
        for (var record : consumer.poll(Duration.ofMillis(100))) {
            processCandle(record.value());
            consumer.commitSync(Map.of(
                new TopicPartition(record.topic(), record.partition()),
                new OffsetAndMetadata(record.offset() + 1)
            ));
        }
    }
}
```

Подтверждается следующая позиция только того раздела, чья запись обработана. Если `processCandle` завершился ошибкой, подтверждение этой записи не выполняется. Ошибки, повторные попытки, корректную остановку и восстановление студент реализует в своем сервисе.

`poll(...)` также обеспечивает вступление в группу и назначение разделов. Одна подписка `subscribe(...)` еще не означает, что получатель готов. Для ответов регистрации создайте получателя и активируйте его до отправки запроса. Один экземпляр `KafkaConsumer` обслуживается одним потоком.

Официальные описания: [получатель Java](https://kafka.apache.org/41/javadoc/org/apache/kafka/clients/consumer/KafkaConsumer.html), [отправитель Java](https://kafka.apache.org/41/javadoc/org/apache/kafka/clients/producer/KafkaProducer.html).

## Рабочий пример на Python

Пример использует `confluent-kafka`. Он проверяет соединение, регистрируется, отправляет сигнал состояния, читает свечи и отвечает `HOLD`. Это минимальный пример протокола, а не реализация стратегии или восстановления через базу.

Установка в отдельное окружение:

```bash
python3 -m venv .venv
source .venv/bin/activate
python -m pip install 'confluent-kafka==2.12.0'
```

В PowerShell активация: `.venv\Scripts\Activate.ps1`. На компьютере также должен быть доступен набор доверенных сертификатов.

Настройки задаются через окружение. Значения в угловых скобках замените выданными преподавателем:

```bash
export KAFKA_BOOTSTRAP_SERVERS='omsu.7bits.it:9094'
export KAFKA_USERNAME='<логин Kafka>'
export KAFKA_PASSWORD='<пароль Kafka>'
export ACCOUNT_SECRET_KEY='<регистрационный ключ>'
export ACCOUNT_ID='ivanov-ii'
export ACCOUNT_NAME='Иванов Иван'
export GROUP_ID='group-1'
export STRATEGY_ID='hold-ivanov'
export SERVICE_NAME='strategy-ivanov'
export KAFKA_GROUP_ID='strategy-ivanov-v1'
export CANDLE_TOPIC='<тема от преподавателя>'
```

Сначала выполните `python kafka_student.py --check`: он получает метаданные и не регистрирует аккаунт. Для работы сервиса выполните `python kafka_student.py`. До первого запуска свечей дождитесь сообщения о регистрации.

Полный файл `kafka_student.py`:

```python
"""Minimal authenticated Kafka client: registration, heartbeat and HOLD."""

import argparse
from collections import OrderedDict
from datetime import datetime, timezone
import json
import os
import time
import uuid


def utc_now():
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


def required(name):
    value = os.environ.get(name, "").strip()
    if not value:
        raise ValueError(f"Не задана переменная {name}")
    return value


def kafka_config():
    config = {
        "bootstrap.servers": os.environ.get(
            "KAFKA_BOOTSTRAP_SERVERS", "omsu.7bits.it:9094"),
        "security.protocol": "SASL_SSL",
        "sasl.mechanism": "SCRAM-SHA-256",
        "sasl.username": required("KAFKA_USERNAME"),
        "sasl.password": required("KAFKA_PASSWORD"),
        "enable.ssl.certificate.verification": True,
        "ssl.endpoint.identification.algorithm": "https",
    }
    if os.environ.get("KAFKA_CA_LOCATION"):
        config["ssl.ca.location"] = os.environ["KAFKA_CA_LOCATION"]
    return config


def envelope(kind, service, payload, correlation=None, cause=None):
    event_id = str(uuid.uuid4())
    return {
        "eventId": event_id, "eventType": kind, "schemaVersion": "1.0",
        "occurredAt": utc_now(), "correlationId": correlation or event_id,
        "causationId": cause, "producer": service, "payload": payload,
    }


def make_hold(candle, identity):
    payload = candle["payload"]
    return envelope(
        "strategy.recommendation.created", identity["serviceName"], {
            "recommendationId": str(uuid.uuid4()),
            "sourceEventId": candle["eventId"], "runId": payload["runId"],
            "secretKey": identity["secretKey"],
            "accountId": identity["accountId"], "groupId": identity["groupId"],
            "strategyId": identity["strategyId"],
            "instrument": payload["instrument"]["ticker"],
            "sequenceNumber": payload["sequenceNumber"],
            "signal": "HOLD", "confidence": 0, "suggestedQuantity": 0,
            "dataQuality": "OK", "reason": "Учебная заглушка",
            "processingTimeMs": 0, "metadata": {},
        }, candle["correlationId"], candle["eventId"])


def publish(producer, topic, key, event):
    delivered = []
    producer.produce(
        topic, key=key.encode(),
        value=json.dumps(event, ensure_ascii=False).encode(),
        on_delivery=lambda error, message: delivered.append(error))
    remaining = producer.flush(5)
    if remaining or not delivered or delivered[0] is not None:
        raise RuntimeError("Не подтверждена публикация; чтение не подтверждено")


def read_event(consumer, timeout=0):
    message = consumer.poll(timeout)
    if message is None:
        return None
    if message.error():
        raise RuntimeError(f"Ошибка Kafka: {message.error().code()}")
    if message.value() is None:
        raise ValueError("Пустое сообщение")
    return message, json.loads(message.value())


def wait_assignment(consumer):
    deadline = time.monotonic() + 30
    while not consumer.assignment():
        if time.monotonic() > deadline:
            raise TimeoutError("Не назначены разделы темы ответов")
        consumer.poll(0.2)


def main():
    from confluent_kafka import Consumer, Producer

    parser = argparse.ArgumentParser()
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    config = kafka_config()
    producer = Producer({**config, "enable.idempotence": True})
    metadata = producer.list_topics(timeout=10)
    if args.check:
        print("Kafka: TLS и авторизация работают; тем:", len(metadata.topics))
        return

    identity = {
        "secretKey": required("ACCOUNT_SECRET_KEY"),
        "accountId": required("ACCOUNT_ID"),
        "accountName": required("ACCOUNT_NAME"),
        "groupId": required("GROUP_ID"),
        "strategyId": required("STRATEGY_ID"),
        "strategyName": "Учебная заглушка HOLD",
        "serviceName": required("SERVICE_NAME"),
        "description": "Проверка обмена с платформой",
    }
    candle_topic = required("CANDLE_TOPIC")
    expected = {candle_topic, "account.registration.request",
                "account.registration.result", "account.service.heartbeat",
                "strategy.recommendation.created", "strategy.recommendation.result"}
    if any(topic not in metadata.topics or metadata.topics[topic].error
           for topic in expected):
        raise ValueError("Нужная тема отсутствует; уточните настройки у преподавателя")

    group = required("KAFKA_GROUP_ID")
    common = {**config, "enable.auto.commit": False, "enable.auto.offset.store": False,
              "allow.auto.create.topics": False}
    answers = Consumer({**common, "group.id": group + ".answers",
                        "auto.offset.reset": "earliest"})
    candles = Consumer({**common, "group.id": group + ".candles",
                        "auto.offset.reset": "earliest"})
    started = utc_now()
    instance = str(uuid.uuid4())
    processed = 0
    published = 0
    last_sequence = None
    seen = OrderedDict()
    try:
        answers.subscribe(["account.registration.result", "strategy.recommendation.result"])
        wait_assignment(answers)
        registration = envelope("account.registration.request", identity["serviceName"], identity)
        publish(producer, "account.registration.request", identity["serviceName"], registration)
        deadline = time.monotonic() + 30
        while True:
            if time.monotonic() > deadline:
                raise TimeoutError("Нет ответа регистрации; проверьте настройки с преподавателем")
            received = read_event(answers, 0.2)
            if received is None:
                continue
            message, event = received
            own = (event.get("eventType") == "account.registration.result"
                   and event.get("causationId") == registration["eventId"])
            answers.commit(message=message, asynchronous=False)
            if own:
                if event["payload"].get("status") != "REGISTERED":
                    raise RuntimeError("Регистрация отклонена; проверьте регистрационный ключ")
                break

        print("Регистрация подтверждена; читаю тему:", candle_topic)
        candles.subscribe([candle_topic])
        next_heartbeat = 0
        while True:
            if time.monotonic() >= next_heartbeat:
                heartbeat = envelope("account.service.heartbeat", identity["serviceName"], {
                    **{key: identity[key] for key in
                       ("secretKey", "accountId", "groupId", "strategyId", "serviceName")},
                    "instanceId": instance, "status": "UP", "startedAt": started,
                    "sentAt": utc_now(), "processedCandles": processed,
                    "publishedRecommendations": published,
                    "lastProcessedSequenceNumber": last_sequence, "metadata": {},
                })
                publish(producer, "account.service.heartbeat", identity["serviceName"], heartbeat)
                next_heartbeat = time.monotonic() + 5

            received = read_event(answers)
            if received is not None:
                message, event = received
                payload = event.get("payload", {})
                if (event.get("eventType") == "strategy.recommendation.result"
                    and payload.get("accountId") == identity["accountId"]
                    and payload.get("strategyId") == identity["strategyId"]):
                    print("Результат:", payload.get("instrument"),
                          payload.get("sequenceNumber"),
                          payload.get("accountExecution", {}).get("status"))
                answers.commit(message=message, asynchronous=False)

            received = read_event(candles, 0.1)
            if received is None:
                continue
            message, event = received
            if event.get("eventType") != "market.candle.closed":
                candles.commit(message=message, asynchronous=False)
                continue
            event_id = event["eventId"]
            if event_id not in seen:
                recommendation = make_hold(event, identity)
                publish(producer, "strategy.recommendation.created", event_id, recommendation)
                seen[event_id] = True
                if len(seen) > 4096:
                    seen.popitem(last=False)
                processed += 1
                published += 1
                last_sequence = event["payload"]["sequenceNumber"]
                print("HOLD:", event["payload"]["instrument"]["ticker"], last_sequence)
            candles.commit(message=message, asynchronous=False)
    finally:
        candles.close()
        answers.close()
        producer.flush(5)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        print("Остановлено")
```

Пример использует отдельные группы для ответов и свечей. Подписка на ответы активируется до запроса регистрации. Свечи читаются после успешного ответа. Подтверждение чтения свечи выполняется после подтвержденной отправки рекомендации.

Состояние примера хранится только в памяти. После перезапуска повторная свеча может привести к новой рекомендации. Для следующих заданий нужны постоянное хранение, сохраненная идентичность ответа и согласованная обработка повторов. При очень быстром историческом прогоне синхронная отправка этого примера может не уложиться в окно: сначала используйте спокойный темп, затем улучшайте обработчик.

Описание методов библиотеки: [официальная документация клиента Python](https://docs.confluent.io/platform/current/clients/confluent-kafka-python/html/index.html).
