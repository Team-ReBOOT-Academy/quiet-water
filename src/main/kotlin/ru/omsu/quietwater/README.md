# `ru.omsu.quietwater`

Корень сервиса. Слои не зависят внутрь наружу: домен не знает про Kafka и HTTP.

- `QuietWaterApplication.kt` — собирает сервисы, поднимает HTTP на Netty и Kafka-слушатель, при заданной базе восстанавливает снимок, а при остановке корректно их гасит.
- [domain](domain/README.md) — свечи, сигнал и стек трёх лагерей.
- [application](application/README.md) — сценарии и порты, без брокера и фреймворка.
- [adapter](adapter/README.md) — Kafka, конфиг, логи, health, память и Postgres.
- [api](api/README.md) — HTTP-маршруты и ответы.
- [data](data/README.md) — пустой пакет. Состояние хранит адаптер.
