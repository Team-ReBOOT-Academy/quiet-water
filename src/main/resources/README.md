# Ресурсы

Файлы попадают в classpath собранного сервиса.

- `application.conf` — значения по умолчанию: HTTP, Kafka, типы событий, тексты базы и параметры стека. `N`, `M`, `W`, `T` и зоны RSI перекрываются окружением.
- `db/migration/V1__candles_recommendations_and_state.sql` — таблицы снимка Postgres. Flyway применяет файл при старте, если база задана.
- `logback.xml` — лог в консоль на уровне INFO; Netty и клиент Kafka приглушены до WARN.
