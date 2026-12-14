# Готовность quiet-water

Ссылка открывает файл целиком. Предпросмотр Cursor не переходит по якорю после `#` и показывает ошибку поиска.

## Этап 1. Каркас сервиса

- [ ] **да.** Проектный документ хранится в Git и содержит назначение, цели, задачи, границы, внешние системы, состав компонентов, роли, инструменты, допущения и открытые вопросы. [Документ](docs/project-description.md)
- [ ] **да.** Границы отделяют сервис торговой стратегии от преподавательской платформы и других внешних систем. Раздел «2. Границы проекта». [Границы](docs/project-description.md)
- [ ] **да.** Для взаимодействий, ролей и инструментов есть обоснование, а не только перечень названий. Разделы «5. Роли и ответственность» и «6. Выбор инструментов». [Роли и инструменты](docs/project-description.md)
- [ ] **да.** Проект собирается одной командой без среды разработки. Раздел «Команды сборки и запуска без среды разработки». [Команды](README.md)
- [ ] **да.** Контейнер стартует без запросов в консоли, `GET /health` отвечает HTTP 200, `docker stop` завершает процесс по SIGTERM примерно за секунду, без таймаута и SIGKILL. [Dockerfile](Dockerfile), [раздел Docker в README](README.md)
- [ ] **да.** `GET /health` доступен без авторизации и возвращает HTTP 200 с полями `status`, `service`, `version` и `components`. [Маршрут](src/main/kotlin/ru/omsu/quietwater/api/health/HealthRoutes.kt), [поля ответа](src/main/kotlin/ru/omsu/quietwater/api/dto/HealthResponse.kt), [тест](src/test/kotlin/ru/omsu/quietwater/api/HealthRoutesTest.kt)
- [ ] **да.** Конфигурация задаётся переменными окружения, секреты не попадают в Git. [Образец окружения](.env.example), [игнор](.gitignore) `.env`, [чтение окружения](src/main/kotlin/ru/omsu/quietwater/adapter/config/EnvConfig.kt)
- [ ] **да.** По README другой человек понимает назначение сервиса, собирает и запускает его. [README](README.md)

## Этап 2. Регистрация и брокер

- [ ] **да.** Контекстная и компонентная схемы лежат в Git, читаются без специального окружения и не противоречат проектному документу. [Контекст](docs/context-diagram.md), [компоненты](docs/component-diagram.md)
- [ ] **да.** В системе учёта задач есть план работ, ссылка на него стоит в README. [Задачи](docs/tasks.md), [ссылка в README](README.md)
- [ ] **да.** После регистрации платформа показывает студента, учебную группу, стратегию и сервис: Щербак Руслан, МПБ-401, quiet-water, quiet-water. Эти поля уходят в `account.registration.request`. [Запрос регистрации](src/main/kotlin/ru/omsu/quietwater/adapter/kafka/outbound/RequestRegistration.kt), [поля запроса](src/main/kotlin/ru/omsu/quietwater/adapter/kafka/dto/RegistrationRequestPayload.kt)
- [ ] **да.** Повторный запуск берёт те же идентификаторы студента, стратегии, имени, группы и ключа. Новый студент из других значений не собирается. [Идентификаторы](src/main/resources/application.conf), [повтор запроса только пока регистрация не завершена](src/main/kotlin/ru/omsu/quietwater/adapter/kafka/outbound/RequestRegistration.kt)
- [ ] **да.** Сервис читает `market.candle.closed` из темы `market.candle.internal`. Живая последовательность идёт: свечи пишутся в `candle.received`. [Подписка](src/main/kotlin/ru/omsu/quietwater/adapter/kafka/inbound/KafkaCandleListener.kt), [проверка события](src/main/kotlin/ru/omsu/quietwater/adapter/kafka/CandleEventValidator.kt)
- [ ] **да.** Адрес брокера и `secretKey` не зашиты в исходный код: адрес берётся из окружения, ключ — из `SECRET_KEY` или логина Kafka. [Окружение](src/main/kotlin/ru/omsu/quietwater/adapter/config/EnvConfig.kt), [свойства клиента](src/main/kotlin/ru/omsu/quietwater/adapter/kafka/KafkaClientProperties.kt)
- [ ] **да.** После обрыва брокера цикл соединения поднимает клиента снова и не завершает процесс. [Цикл переподключения](src/main/kotlin/ru/omsu/quietwater/adapter/kafka/inbound/KafkaCandleListener.kt)

## Этап 3. Свеча и рекомендация HOLD

- [ ] **да.** Сценарии описывают нормальный ход, значимые альтернативы и наблюдаемый результат. [Сценарии](docs/use-cases.md)
- [ ] **да.** Требования и задачи согласованы со сценариями. [Требования](docs/requirements.md), [задачи](docs/tasks.md)
- [ ] **да.** На каждую корректную свечу сервис публикует ровно одну рекомендацию стека. Публикация возможна только после принятой регистрации, и в журнале у свечи есть `recommendation.published` с тем же `sourceEventId`. [Сборка рекомендации](src/main/kotlin/ru/omsu/quietwater/application/candle/ProcessClosedCandle.kt), [стек](src/main/kotlin/ru/omsu/quietwater/domain/strategy/StackedIntradayStrategy.kt)
- [ ] **да.** Рекомендация совпадает с контрактом и связана с исходной свечой через `sourceEventId`, `correlationId`, `causationId`, `runId` и `sequenceNumber`. [Публикация](src/main/kotlin/ru/omsu/quietwater/adapter/kafka/outbound/KafkaRecommendationPublisher.kt), [поля](src/main/kotlin/ru/omsu/quietwater/adapter/kafka/dto/RecommendationPayloadDto.kt)
- [ ] **да.** Некорректное сообщение не останавливает получателя: ошибка пропускается, смещение фиксируется, чтение продолжается. [Отказ до обработки](src/main/kotlin/ru/omsu/quietwater/adapter/kafka/inbound/IncomingEventHandler.kt), [пропуск записи](src/main/kotlin/ru/omsu/quietwater/adapter/kafka/inbound/KafkaCandleListener.kt)
- [ ] **да.** Рекомендация уходит в том же цикле обработки, примерно через 100 мс после `candle.received`. Журнал пишет `recommendation.published` уже после отправки в брокер. [Отправка](src/main/kotlin/ru/omsu/quietwater/adapter/kafka/outbound/KafkaRecommendationPublisher.kt)
- [ ] **да.** Преобразование входного события проверено автоматическим тестом на отдельном примере сообщения. [Тест](src/test/kotlin/ru/omsu/quietwater/adapter/kafka/CandleToRecommendationTest.kt), [пример](src/test/resources/messages/market.candle.closed.json)

## Этап 4. Торговый алгоритм

- [ ] **да.** Одинаковая последовательность свечей даёт тот же сигнал: в расчёте нет случайности. Повтор той же свечи возвращает уже принятое решение. [Стратегия](src/main/kotlin/ru/omsu/quietwater/domain/strategy/StackedIntradayStrategy.kt), [тест повторной свечи](src/test/kotlin/ru/omsu/quietwater/domain/StackedIntradayStrategyTest.kt)
- [ ] **да.** Окно, позиция и журнал разделены по `runId` и инструменту. Позиция дополнительно разделена по `tradingDate`. [Окно](src/main/kotlin/ru/omsu/quietwater/adapter/persistence/InMemoryInstrumentWindowStore.kt), [тест разных прогонов](src/test/kotlin/ru/omsu/quietwater/adapter/persistence/InMemoryInstrumentWindowStoreTest.kt)
- [ ] **да.** Сигнал считается только по свечам до текущей включительно. Следующая свеча не меняет уже прочитанный RSI. [Тест без будущих свечей](src/test/kotlin/ru/omsu/quietwater/domain/StackedIntradayStrategyTest.kt)
- [ ] **да.** Периоды, пороги, горизонт, комиссия и размер позиции лежат в конфигурации. [Параметры](src/main/resources/application.conf), [сборка стратегии](src/main/kotlin/ru/omsu/quietwater/adapter/config/EnvConfig.kt)
- [ ] **да.** Модульные тесты закрывают прогрев, HOLD, одну позицию, горизонт, стоп, тейк, короткую позицию, `FLATTEN`, `OUTSIDE_MAIN_SESSION` и свечу не по порядку. [Стратегия](src/test/kotlin/ru/omsu/quietwater/domain/StackedIntradayStrategyTest.kt), [лагеря](src/test/kotlin/ru/omsu/quietwater/domain/ModelExpertsTest.kt). Бумажное сравнение других правил на том же стеке записано отдельно и публикуемый порог в два лагеря не меняет: [исследование](paper-research.md).
- [ ] **да.** Открытая позиция ключуется вместе с торговой датой и на следующую дату не переносится. [Ключ позиции](src/main/kotlin/ru/omsu/quietwater/domain/strategy/StackedIntradayStrategy.kt)
- [ ] **да.** `FLATTEN` и `OUTSIDE_MAIN_SESSION` закрывают позицию правилом стратегии: сигнал противоположный позиции, `positionEffect = CLOSE`, `targetPosition = 0`. [Закрытие](src/main/kotlin/ru/omsu/quietwater/domain/strategy/StackedIntradayStrategy.kt), [тест FLATTEN](src/test/kotlin/ru/omsu/quietwater/domain/StackedIntradayStrategyTest.kt)

## Этап 5. PostgreSQL и восстановление состояния

- [ ] **да.** Пустая база получает таблицы только из версионируемой миграции Flyway. В коде нет отдельного создания схемы. [Миграция](src/main/resources/db/migration/V1__candles_recommendations_and_state.sql), [запуск миграции](src/main/kotlin/ru/omsu/quietwater/adapter/persistence/DatabaseRuntime.kt)
- [ ] **да.** После восстановления окна, позиции и журнала следующая свеча продолжает расчёт, а не открывает вторую позицию. [Восстановление](src/main/kotlin/ru/omsu/quietwater/application/candle/ProcessClosedCandle.kt), [тест перезапуска](src/test/kotlin/ru/omsu/quietwater/application/RestartRecoveryTest.kt)
- [ ] **да.** Повторная доставка той же свечи возвращает прежние `eventId` и рекомендацию. Окно и курсор не растут. [Тот же тест](src/test/kotlin/ru/omsu/quietwater/application/RestartRecoveryTest.kt)
- [ ] **да.** `source_event_id` — первичный ключ сохранённой рекомендации и причина в исходящем сообщении. [Таблица](src/main/resources/db/migration/V1__candles_recommendations_and_state.sql), [публикация](src/main/kotlin/ru/omsu/quietwater/adapter/kafka/outbound/KafkaRecommendationPublisher.kt)
- [ ] **да.** Тест поднимает PostgreSQL, записывает открытую позицию и дважды запускает живой процесс. Оба старта читают те же 10 свечей и 1 позицию, `/health` видит базу, повтор той же свечи не создаёт вторую рекомендацию. [Подъём PostgreSQL](src/test/kotlin/ru/omsu/quietwater/application/PostgresProcessRestartTest.kt)
