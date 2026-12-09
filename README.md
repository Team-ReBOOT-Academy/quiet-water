# Quiet Water (`quiet-water`)

Студенческий **strategy-service** для преподавательской платформы ОмГУ
([Teacher Trading Platform](https://omsu.7bits.it/)).

Сервис не торгует на реальной бирже и не считает виртуальный портфель.
Он стоит снаружи платформы: на каждую закрытую свечу отвечает одним
решением `BUY` / `SELL` / `HOLD` и отдаёт диагностику `GET /health`.

Автор: **llnightll**  
Проектный документ: [docs/project-description.md](docs/project-description.md)  
Схемы: [контекст](docs/context-diagram.md), [компоненты](docs/component-diagram.md), [GitDiagram](docs/gitdiagram.md)  
Сценарии: [docs/use-cases.md](docs/use-cases.md)  
Требования: [docs/requirements.md](docs/requirements.md)  
Задачи: [docs/tasks.md](docs/tasks.md)  
Готовность: [docs/readiness.md](docs/readiness.md)  
Бумажное сравнение правил: [docs/paper-research.md](docs/paper-research.md)  
Идентификатор сервиса / `strategyId`: `quiet-water`

## Стратегия

Публикуемый сигнал — `stacked-intraday`. Пока два лагеря не согласны, наружу уходит `HOLD`.

Три лагеря, у каждого один голос:

1. **Возврат** — RSI(14) из зон 30/70, VWAP, свечные модели с объёмом выше среднего, ложный пробой.
2. **Продолжение** — EMA и полосы Боллинджера на минутном потоке, EMA и MACD на пятиминутном, старший интервал, три солдата.
3. **Пробой** — сжатие Боллинджера и импульс из диапазона.

Лагерь получает сторону, только если за неё минимум два правила. Сделка открывается, только если на одной стороне минимум два допущенных лагеря. Допуск лагеря — не меньше `min-resolved` собственных выходов в окне `W`, и их среднее остаётся положительным после удаления самой большой прибыли. В журнал пишется закрытие свечи выхода минус круговая комиссия. Выход — по стопу, тейку, через `M` свечей или в фазах `FLATTEN` и `OUTSIDE_MAIN_SESSION`. Позиция одна.

Пороги `N`, `M`, `W`, `T` и зоны RSI читаются из окружения. Остальные параметры стека — из `application.conf`. Языковая модель в решение не входит.

Сравнение одного лагеря с фильтром EMA(200) и остальных правил на одном ряде лежит в [docs/paper-research.md](docs/paper-research.md). Этот результат в публикуемый сигнал не перенесён.

Если заданы `DATABASE_JDBC_URL`, `DATABASE_USER` и `DATABASE_PASSWORD`, свечи, позиция, журнал лагерей и неподтверждённые рекомендации лежат в Postgres и поднимаются после перезапуска. Без этих переменных состояние живёт в процессе, а `/health` показывает базу как ненастроенную.

## Требования к окружению

Собрать и запустить **без IDE** можно двумя способами: Gradle Wrapper или Docker.
На машине достаточно одного из вариантов.

**Вариант A — локальная JVM**

- JDK **25** (тем же major, что в образе)
- доступ в сеть при первом `./gradlew` (wrapper качает дистрибутив Gradle сам)
- `curl` для проверки `/health`

**Вариант B — только Docker**

- Docker Engine 24+
- JDK на хосте не нужен

Секреты Kafka преподаватель выдаёт отдельно. В Git их нет.
Имена переменных — в `.env.example`.
Пока адрес брокера не задан, сервис поднимается в статусе `DEGRADED` и не завершается.

<a id="commands"></a>

## Команды сборки и запуска без среды разработки

Команды ниже — контракт запуска каркаса на Kotlin/Ktor. Их же нужно
повторить в CI или на машине преподавателя.

### Gradle Wrapper

```bash
chmod +x ./gradlew
./gradlew test
./gradlew run
```

В другом терминале:

```bash
curl -s http://127.0.0.1:8888/health
```

Ожидаемый ответ живого каркаса (задание 1, Kafka ещё не подключена):

```json
{
  "status": "DEGRADED",
  "service": "quiet-water",
  "version": "1.0.0",
  "components": {
    "kafka": {
      "status": "DOWN",
      "details": "broker is not configured"
    },
    "database": {
      "status": "DOWN",
      "details": "database is not configured"
    }
  }
}
```

Код ответа HTTP — **200**, даже если `status` равен `DEGRADED`.
Авторизация на `/health` не нужна.

Если брокер задан, но временно недоступен, процесс не завершается:
в `components.kafka.details` будет `broker is temporarily unavailable`, HTTP остаётся 200.
После `account.registration.rejected` причина пишется в лог, рекомендации не публикуются.

Остановка локального процесса: `Ctrl+C`. Приложение должно закрыть
HTTP-сервер и выйти с кодом 0.

Собрать дистрибутив без IDE:

```bash
./gradlew installDist
./build/install/quiet-water/bin/quiet-water
```

<a id="docker"></a>

### Docker (предпочтительный способ «без среды разработки»)

```bash
./gradlew installDist
docker build -t quiet-water:1.0.0 .
docker run --rm -p 8888:8888 --env-file .env --name quiet-water quiet-water:1.0.0
```

Проверка и остановка:

```bash
curl -s http://127.0.0.1:8888/health
docker stop quiet-water
```

Переменные окружения передавать через `--env` / `--env-file`, не запекать
в образ. Пароли и ключи в репозиторий не класть.

Контейнер должен корректно завершаться по `SIGTERM` (`docker stop`).

## Каталоги

В каждой рабочей папке лежит свой `README.md`.

- [src](src/README.md) — код сервиса и тесты
- [docs](docs/README.md) — замысел, требования, сценарии и схемы
- [gradle](gradle/README.md) — обёртка сборки
- [.github](.github/README.md) — проверки в GitHub Actions

## Что сознательно не входит в этот репозиторий

- UI — наблюдение портфелей уже есть на платформе
- учётные данные Kafka и строка Postgres — их нет в Git
- реальные заявки брокеру — платформа их не отправляет

Подробные границы, роли, контракт событий и обоснование Kotlin/Ktor —
в [docs/project-description.md](docs/project-description.md).
