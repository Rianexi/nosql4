# Лабораторная работа №4: ArangoDB — результаты

## Итоговый запуск

Стенд собран 16 декабря 2026 года. ArangoDB `3.12.14`, CouchDB `3.4.3`, Etcd `3.5.15`, Cassandra `4.1`; приложение Spring Boot 3.2.5 запускалось на Java 21 внутри Docker-сети `nosql4_default`. Основные CRUD API по-прежнему используют CouchDB, временные счётчики — Etcd, аудит — Cassandra. ArangoDB хранит производную графовую проекцию, поэтому при недоступности графа исходные CRUD операции продолжаются.

Полный набор Maven тестов выполнен в контейнере `maven:3.9-eclipse-temurin-21`, подключённом к сервисам `nosql4`:

| Набор | Тестов | Ошибок | Результат |
|---|---:|---:|---|
| `AuditPageTokenCodecTest` | 3 | 0 | PASS |
| `HourBucketsTest` | 1 | 0 | PASS |
| `GraphApiTest` | 6 | 0 | PASS |
| `OrderServiceConcurrencyTest` | 1 | 0 | PASS |
| `DocumentApiTest` | 3 | 0 | PASS |
| **Всего** | **14** | **0** | **PASS** |

Тестовый контейнер подключается к Compose сети по DNS-именам `couchdb`, `couchdb-replica`, `etcd` и `arangodb`. Для реплики API тест получает `TEST_COUCH_REPLICA_URL`; тестовая конфигурация Etcd использует `ETCD_ENDPOINT`. Эти параметры устраняют скрытые зависимости от `localhost` внутри изолированного контейнера.

Команда воспроизведения полного набора из PowerShell:

```powershell
docker compose up -d
docker run --rm --network nosql4_default `
  -e LIBRARY_COUCH_URL=http://couchdb:5984 `
  -e ETCD_ENDPOINT=http://etcd:2379 `
  -e LIBRARY_ARANGO_URL=http://arangodb:8529 `
  -e TEST_COUCH_REPLICA_URL=http://couchdb-replica:5984 `
  -e LIBRARY_CASSANDRA_ENABLED=false `
  -v "${PWD}:/workspace" -v nosql4-maven-cache:/root/.m2 `
  -w /workspace maven:3.9-eclipse-temurin-21 mvn test
```

## Модель графовой проекции

Источником истины остаются документы CouchDB. `events` проецируются по стабильному ID события; заказы получают стабильный ID и отдельную вершину. Профиль читателя формируется из стабильного ключа, связанного с заказом. Коллекции `interactions` хранят действие покупки как документ взаимодействия. Схема создаётся при старте приложения.

| Тип | Коллекция | Идентификатор / поля | Смысл |
|---|---|---|---|
| Пользователь | `users` | SHA-256 ключ стабильного `readerCard` либо login; `externalId`, `displayName` | Один читатель — одна вершина при любом числе заказов |
| Событие | `events` | исходный `Event.id`, `title`, `type`, `dateTime` и другие поля | Документная проекция события |
| Заказ | `orders` | исходный `Order.id`, `eventId`, `status`, `seats` | Документная проекция заказа |
| Взаимодействие | `interactions` | ключ заказа, `kind`, `userId`, `eventId`, `orderId` | Факт взаимодействия пользователя |
| Подписка | `follows` | `_from`, `_to`, `type`, метаданные действия | Направленная связь пользователь → пользователь |
| Просмотр | `views` | `_from`, `_to`, `type`, время | Пользователь → событие |
| Покупка | `purchases` | `_from`, `_to`, `type`, `createdAt` | Пользователь → заказ |
| Посещение | `attends` | `_from`, `_to`, `type`, время | Пользователь → событие |

Named graph `social` содержит edge definitions для `follows`, `views`, `purchases`, `attends`. На поле `users.externalId` создаётся persistent index; это же поле использует демонстрационный индексируемый запрос. Повторная проекция заказа выполняется UPSERT по стабильному ключу. Ключ читателя — детерминированный SHA-256 от исходного `readerCard`, а не от order ID.

### Синхронизация удаления

Удаление события сначала проходит прежнюю проверку CouchDB: события с заказами удалить нельзя. После успешного удаления сервис удаляет графовую вершину события и связанные с ней `views`/`attends`. Если ArangoDB недоступна, графовый сервис логирует ошибку и регистрирует `delete:event:<id>` в pending sync, сохраняя прежний успешный ответ CRUD. `GET /api/graph/sync/pending` показывает очередь; `POST /api/graph/sync/repair` повторно проецирует существующие события/заказы и повторяет pending удаления и просмотров.

### Составная операция

Оформление заказа остаётся документной операцией CouchDB: проверяется `_rev`, атомарно уменьшается остаток мест и записывается embedded order. Затем существующий код обновляет документ заказа и производную проекцию ArangoDB: документ `orders`, вершину `users`, ребро `purchases` и документ `interactions`. Ответ старого endpoint заказов не зависит от успешности графовой проекции.

## API обхода и кратчайшего пути

| Маршрут | Операция | AQL |
|---|---|---|
| `GET /api/graph/reachable/{user}?types=FOLLOWS,VIEWED&depth=3` | Исходящий обход до `depth`, ограниченный типами ребра | `FOR v, e, p IN 1..@depth OUTBOUND ... GRAPH 'social' FILTER e.type IN @types` |
| `GET /api/graph/shortest?from=a&to=b` | Кратчайший путь между пользователями | `OUTBOUND SHORTEST_PATH ... GRAPH 'social'` |
| `GET /api/graph/explain?user=bench-source` | План индексного запроса | `FOR u IN users FILTER u.externalId == @id RETURN u` |
| `GET /api/graph/explain/compare?user=...` | План с persistent index и контрольный scan plan | Сравнивает filter по `externalId` с filter по неиндексированному `displayName` |
| `POST /api/graph/experiment?reads=100&updates=100` | Одновременные чтения и обновления связей | AQL traversal и UPSERT в `follows` |
| `POST /api/graph/follows/{user}` / `DELETE ...` | Создать/удалить направленную подписку от текущего login | UPSERT/REMOVE edge `follows` |
| `POST /api/graph/attends/{eventId}` | Зафиксировать посещение | UPSERT edge `attends` |

В обходе типы связей передаются как allow-list. AQL shortest path строит маршрут по `social`. API закрыто существующей Basic Auth ролью менеджера.

## План индексного запроса

`GET /api/graph/explain?user=bench-source` вернул `code: 200`, `error: false`, `warnings: []`. В плане присутствует `IndexNode` для коллекции `users` с типом индекса `persistent` и полем `externalId`; оптимизатор применил правила `use-indexes` и `remove-filter-covered-by-index`. Контрольный запрос `displayName == @id` показывает `EnumerateCollectionNode`, так как индекс на это поле не задан.

| Показатель плана | Значение |
|---|---:|
| Тип узла чтения | `IndexNode` |
| Коллекция | `users` |
| Индекс | persistent по `externalId` |
| Оценочная стоимость плана | 3.04475 |
| Оценка возвращаемых документов | 1 |
| Фактическое время `EXPLAIN` | 0.000446 с |

Время `EXPLAIN` — время построения плана на этом локальном запуске, а не latency выполнения полноценного пользовательского запроса.

## Эксперимент чтения и обновления связей

Endpoint выполняет чтения обхода и пакет обновлений рёбер двумя параллельными задачами. Набор из 100 чтений и 100 UPSERT обновлений завершился успешно.

| Серия | Чтения | Обновления | Обработано вершин | Обработано рёбер | Время, мс |
|---:|---:|---:|---:|---:|---:|
| 1 | 100 | 100 | 5 489 | 100 | 396.68 |
| 2 | 100 | 100 | 5 436 | 100 | 287.98 |
| 3 | 100 | 100 | 5 434 | 100 | 296.54 |
| **Итого** | **300** | **300** | **16 359** | **300** | **Среднее 327.07; p95 по сериям 396.68** |

Перед измерительными сериями endpoint выполнил одну прогревочную серию. Эти три серии получены на локальном Docker стенде; количество посещённых вершин варьировалось, поскольку чтения выполнялись одновременно с поступлением новых follow-рёбер. Один короткий запуск не характеризует производительность другого оборудования и нагрузки.

## Ошибки, исправленные во время интеграции

Первый HTTP smoke test обнаружил ответ ArangoDB `501`: сервер отклонял `Transfer-Encoding: chunked`. Тела запросов графового клиента переведены в сериализованные JSON byte arrays с известной длиной, после чего endpoint эксперимента вернул метрики, а `EXPLAIN` — `IndexNode`. Также из compose удалён mount локального CouchDB ini, из-за которого сервис завершался с кодом 1. CouchDB запускается на выделенных томах `couch-data-lab4` и `couch-replica-data-lab4`.

Для сокращения времени старта Cassandra 3 узла запускаются параллельно; ранее `depends_on: service_healthy` связывал запуск второго и третьего узлов в последовательную цепочку. Контейнеры больше не используют фиксированные имена, конфликтовавшие с другими лабораторными стендами. `docker compose up -d` успешно завершился; узлы проходят собственные healthchecks.

## Ограничения результата

- Нагрузочная выборка ограничена тремя измерительными сериями по 100/100; latency зависит от состояния Docker Desktop и диска.
- Подписки управляются API; просмотры пишутся при открытии события; посещения добавляются отдельным API. Аутентифицированные manager logins выступают внешними идентификаторами для этих социальных действий.
- Проекция не является транзакцией между CouchDB и ArangoDB. Отложенные ошибки учитываются в локальном pending registry процесса; при перезапуске процесса этот registry теряется. Repair восстанавливает существующие CouchDB проекции и pending задачи текущего процесса.
- В тестах Cassandra отключена (`LIBRARY_CASSANDRA_ENABLED=false`), остальные существующие интеграции CouchDB/Etcd проверялись полным suite. ArangoDB отдельно проверена API smoke test и AQL `EXPLAIN`.
