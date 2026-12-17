# Лабораторная работа №4: ArangoDB — полный отчёт о выполнении

Дата итоговой проверки: 17 декабря 2026 г.

## 1. Стенд и итоги запуска

Приложение `nosql4` (Spring Boot 3.2.5) продолжает использовать хранилища лабораторных №1–№3 и добавляет ArangoDB как **производную графовую проекцию** существующих данных.

| Компонент | Версия / адрес | Роль |
|---|---|---|
| ArangoDB | `3.12.14`, `http://localhost:8529` (`root/admin`) | Графовая проекция, named graph `social`, AQL, EXPLAIN/PROFILE |
| CouchDB | `3.4.3`, `http://localhost:5984` и реплика `5985` | Источник истины для событий и заказов, CRUD API |
| Etcd | `3.5.15`, `http://localhost:2379` | Временные заявки, настройки, счётчики, кэш поиска |
| Cassandra | `4.1`, три узла, `localhost:9042/9043/9044` | Журнал REST-обращений (лабораторная №3) |
| Java / Maven | JDK `17.0.17`, Maven `3.9.16` | Сборка, запуск приложения и тесты |
| Docker | Docker `29.4.2`, Compose `v5.1.3` | Локальный стенд |

## 2. Результаты тестов

Полный набор Maven-тестов: **15 тестов, 0 failures, 0 errors, 0 skipped**.

| Набор | Тестов | Ошибок | Результат |
|---|---:|---:|---|
| `AuditPageTokenCodecTest` | 3 | 0 | PASS |
| `HourBucketsTest` | 1 | 0 | PASS |
| `GraphApiTest` | 7 | 0 | PASS |
| `OrderServiceConcurrencyTest` | 1 | 0 | PASS |
| `DocumentApiTest` | 3 | 0 | PASS |
| **Всего** | **15** | **0** | **PASS** |

Что проверяет `GraphApiTest`:

1. `reachableFiltersByEdgeTypes` — обход `reachable` возвращает достижимые вершины и строго фильтрует по типам рёбер: `FOLLOWS` не возвращает событие, `VIEWED` не возвращает пользователя.
2. `shortestPathReturnsTwoHopRoute` — `SHORTEST_PATH` находит маршрут `A → B → C` из трёх вершин.
3. `deleteEventRemovesGraphEdges` — удаление события через `EventService` удаляет вершину `events` и связанные рёбра `views`/`attends` из ArangoDB.
4. `orderProjectionUsesStableReaderIdentityAndCreatesDocuments` — два заказа с одной `readerCard` дают одну вершину пользователя, документ заказа, ребро `purchases` и документ `interactions`.
5. `explainUsesPersistentIndexAndExperimentMeasuresParallelWork` — EXPLAIN содержит `IndexNode` и `persistent`; контрольный план содержит `EnumerateCollectionNode`; experiment возвращает 3 серии, корректные счётчики вершин/рёбер и 0 ошибок.
6. `profileReportsIndexedSeekAndFullScanStatistics` — PROFILE с индексом показывает `scannedIndex = 1`, `scannedFull = 0`; без индекса — `scannedFull >= 1`, `scannedIndex = 0`.
7. `apiRejectsUnboundedExperiments` — API отклоняет `reads/updates > 1 000 000` и `threads > 64` с HTTP 422.

Остальные тесты подтверждают сохранение функциональности прошлых лабораторных: конфликт `_rev` и CRUD CouchDB, Mango-поиск, кэш Etcd, репликация, миграция, отказ валидации, конкурентная продажа мест.

Команды проверки:

```powershell
mvn spotless:check
mvn test
mvn package
```

## 3. Архитектура графовой проекции

Источник истины — существующие документы CouchDB. Запись в ArangoDB выполняется после успешной записи в исходное хранилище и не ломает CRUD, если ArangoDB временно недоступна: ошибка логируется и попадает в очередь `pending`.

| Исходное действие | Что проецируется в ArangoDB |
|---|---|
| `EventService.create/update` | UPSERT документа-вершины `events` |
| `EventService.open` (просмотр события пользователем) | UPSERT вершины `users` и ребра `views` с `viewCount` и `lastViewedAt` |
| `EventService.delete` | Удаление вершины `events` и всех входящих рёбер `views`/`attends`; при сбое — pending `delete:event:<id>` |
| `OrderRepository` (оформление/отмена заказа) | **Один AQL-запрос (одна транзакция ArangoDB)**: UPSERT документа `orders`, вершины `users`, ребра `purchases` и документа `interactions` |
| `POST /api/graph/follows/{user}` | UPSERT вершины `users` и ребра `follows` |
| `POST /api/graph/attends/{eventId}` | UPSERT ребра `attends` |
| `POST /api/graph/sync/repair` | Повторная проекция всех событий и заказов, повтор pending-удалений и связей |

Эндпоинты состояния и синхронизации:

- `GET /api/graph/status` — `ready` и размер pending-очереди;
- `GET /api/graph/sync/pending` — несинхронизированные операции;
- `POST /api/graph/sync/repair` — повторная проекция.

Ограничение: pending-очередь хранится в памяти процесса; после перезапуска она очищается, а полная повторная проекция выполняется через `repair`.

## 4. Модель графа: вершины, рёбра, идентификаторы

Named graph: **`social`**.

Вершины (4 типа):

| Тип / коллекция | Стабильный идентификатор | Свойства |
|---|---|---|
| Пользователь `users` | SHA-256 от `readerCard` для читателей или от login для менеджеров; ключ `_key` | `externalId`, `displayName` |
| Событие `events` | исходный `Event.id` (`externalId = id`) | `title`, `type`, `dateTime`, `hall`, `totalSeats`, `freeSeats`, `price`, `status`, `description` |
| Заказ `orders` | исходный `Order.id` | `eventId`, `readerCard`, `readerName`, `seats`, `status`, `createdBy`, `createdAt` |
| Взаимодействие `interactions` | ключ заказа | `kind: PURCHASE`, `userId`, `orderId`, `eventId` |

Направленные рёбра (4 типа):

| Тип / коллекция | Направление | Свойства и стабильный ключ |
|---|---|---|
| `follows` | `users → users` | `type: FOLLOWS`, `createdAt`, `updatedAt`; ключ `hash(follower)_hash(followed)` |
| `views` | `users → events` | `type: VIEWED`, `viewCount`, `lastViewedAt`; ключ `hash(user)_eventId` |
| `purchases` | `users → orders` | `type: PURCHASED`, `createdAt`; ключ = `orderId` |
| `attends` | `users → events` | `type: ATTENDS`, `createdAt`; ключ `hash(user)_eventId` |

Один читатель с разными заказами всегда соответствует одной вершине `users`, потому что ключ строится из `readerCard`, а не из номера заказа.

## 5. API графа

| Маршрут | Назначение |
|---|---|
| `GET /api/graph/reachable/{user}?types=FOLLOWS,VIEWED&depth=3` | Достижимые вершины; `depth` 1–8; фильтр `e.type IN @types` |
| `GET /api/graph/shortest?from=loginA&to=loginB` | Кратчайший путь `SHORTEST_PATH` по named graph `social` |
| `POST /api/graph/follows/{user}` / `DELETE /api/graph/follows/{user}` | Подписка/отписка от текущего Basic Auth login |
| `POST /api/graph/attends/{eventId}` | Посещение события |
| `GET /api/graph/explain?user=...` | EXPLAIN индексного запроса |
| `GET /api/graph/explain/compare?user=...` | Сравнение планов: индекс по `externalId` против сканирования по `displayName` |
| `GET /api/graph/profile?user=...` | PROFILE (реальное выполнение) обоих запросов: статистика и время |
| `POST /api/graph/experiment?reads=100000&updates=100000&threads=8` | Эксперимент: параллельные чтения и обновления связей; максимум 1 000 000 на сторону, `threads` 1–64 |
| `GET /api/graph/status`, `/sync/pending`, `POST /sync/repair` | Состояние и восстановление проекции |

AQL обхода с ограничением типов рёбер:

```aql
FOR v, e, p IN 1..@depth OUTBOUND CONCAT('users/', @user) GRAPH 'social'
  FILTER e.type IN @types
  RETURN DISTINCT v
```

AQL кратчайшего пути:

```aql
FOR v, e IN OUTBOUND SHORTEST_PATH CONCAT('users/', @from) TO CONCAT('users/', @to) GRAPH 'social'
  RETURN {vertex: v, edge: e}
```

## 6. Persistent index и сравнение EXPLAIN / PROFILE

### 6.1 Индекс

При старте создаётся unique persistent index:

```json
{"type": "persistent", "fields": ["externalId"], "unique": true}
```

### 6.2 Набор данных для сравнения

Для проверки плана на большом объёме в `users` добавлено **100 000** документов `profile-0 … profile-99999` (`externalId` уникален, `displayName = profile-name-<i mod 1000>`). Полный размер коллекции после этого — **101 722 документа**.

Документы создавались одним AQL-запросом; 100 000 вставок заняли ~1.56 с. Исходные JSON-артефакты сохранены в каталоге [`docs/arangodb`](arangodb/):

- `explain-compare-100k-users.json`
- `profile-single-lookup.json`
- `profile-100k-index-lookups.json`
- `experiment-100k.json`

### 6.3 EXPLAIN: план с индексом и без

Запрос с индексом:

```aql
FOR u IN users FILTER u.externalId == @id RETURN u
```

Контрольный запрос по неиндексированному полю:

```aql
FOR u IN users FILTER u.displayName == @id RETURN u
```

Результаты `GET /api/graph/explain/compare?user=profile-99999` (`code: 200`, `error: false`, `warnings: []`):

| Показатель | С persistent index | Без индекса (контроль) |
|---|---|---|
| Узлы плана | `SingletonNode → IndexNode → ReturnNode` | `SingletonNode → EnumerateCollectionNode → ReturnNode` |
| Тип чтения | `IndexNode` | `EnumerateCollectionNode` |
| Индекс | `persistent`, `externalId`, `unique: true`, selectivity `1` | — |
| Применённые правила оптимизатора | `use-indexes`, `remove-filter-covered-by-index`, `remove-unnecessary-calculations-2`, `async-prefetch` | `move-filters-into-enumerate`, `optimize-projections`, `async-prefetch` |
| `estimatedCost` плана | **18.60** | **228 876.50** |
| `estimatedNrItems` | **1** | **101 722** |

Разница оценочной стоимости планов — примерно в **12 300 раз**. Оптимизатор заменил полное перечисление коллекции на точечный поиск по persistent index.

### 6.4 PROFILE: фактическое выполнение

`GET /api/graph/profile?user=profile-99999` выполняет оба запроса с `options.profile = true`:

| Метрика `extra.stats` | С индексом | Без индекса |
|---|---:|---:|
| `scannedIndex` | **1** | 0 |
| `scannedFull` | **0** | **101 722** |
| `filtered` | 0 | 101 722 |
| `documentLookups` | 1 | 0 |
| `executionTime`, с | **0.000336** (0.34 мс) | **0.015035** (15.03 мс) |
| `extra.profile.executing`, с | 0.0000625 | 0.014790 |
| Найдено документов | 1 | 0 |

PROFILE подтверждает: индексный запрос читает одну запись индекса и один документ, а контрольный запрос вынужден просканировать всю коллекцию из 101 722 документов.

### 6.5 PROFILE на 100 000 проходах по индексу

Дополнительно выполнен AQL-запрос, который делает **100 000 точечных поисков по `users.externalId`** (поиск `profile-0 … profile-99999`):

```aql
LET ids = (
  FOR i IN 0..99999
    LET k = CONCAT('profile-', i)
    LET u = FIRST(FOR x IN users FILTER x.externalId == k LIMIT 1 RETURN x._key)
    RETURN u
)
RETURN {found: LENGTH(ids), last: ids[99999]}
```

Результат PROFILE (`profile-100k-index-lookups.json`):

| Показатель | Значение |
|---|---:|
| Найдено документов | 100 000 |
| `scannedIndex` | **100 000** |
| `scannedFull` | **0** |
| `documentLookups` | 100 000 |
| `cursorsRearmed` | 99 999 |
| `executionTime` ArangoDB | **0.282 с** |
| Полное время HTTP-запроса | 304 мс |
| `error` | `false` |

То есть 100 тысяч обращений к графовой/документной коллекции прошли строго по индексу, без единого полного сканирования.

## 7. Эксперимент производительности: 100 000 чтений + 100 000 обновлений

### 7.1 Методика

Эндпоинт: `POST /api/graph/experiment?reads=100000&updates=100000&threads=8`.

Перед измерением (вне замеряемого интервала) создаётся изолированный стенд с уникальным префиксом запуска:

- 200 цепочек чтения `reader_i → mid_i → leaf_i` (600 вершин, 400 рёбер `follows`), вершины создаются AQL-вставками;
- 1000 вершин `writer_i` для обновляемых связей;
- одна прогревочная серия: 200 чтений и 200 обновлений (в итоговые метрики не входит).

Измерительная серия (выполнено 3 серии):

- **Чтения**: 100 000 обходов `FOR v, e, p IN 1..2 OUTBOUND CONCAT('users/', @user) GRAPH 'social' FILTER e.type IN @types RETURN v._key` с `types = ['FOLLOWS']`. Каждый обход цепочки из двух рёбер возвращает 2 вершины и проходит 2 ребра. Читатели распределяются по 200 цепочкам.
- **Обновления**: 100 000 `UPSERT` рёбер `follows` между 1000 вершинами `writer_i` (пары `(from, from + offset) mod 1000` без самопетель; для 100 000 обновлений используются 100 000 различных рёбер, в следующих сериях они обновляются повторно).
- **Параллельность**: 8 потоков чтения и 8 потоков обновления (всего 16 рабочих потоков) одновременно стартуют после общего `CountDownLatch`; HTTP-клиент использует пул keep-alive соединений JDK `HttpClient`.
- **Замеряется**: общее время серии (wall-clock latency), средняя задержка одного чтения и одного обновления, число завершённых операций, число обработанных вершин и рёбер, ошибки.

Определения счётчиков:

- `verticesProcessed` — вершины, возвращённые обходами (2 на каждое чтение);
- `traversedEdges` — рёбра, пройденные обходами (2 на каждое чтение);
- `updatedEdges` — успешно выполненные `UPSERT` рёбер `follows`;
- `edgesProcessed = traversedEdges + updatedEdges` — суммарно обработанные рёбра;
- `totalOperations = completedReads + completedUpdates`.

### 7.2 Результаты по сериям

| Серия | Чтений | Обновлений | Потоков чт./обн. | Вершин обработано | Рёбер пройдено | Рёбер обновлено | Рёбер всего | Ошибок | Время серии, мс | Операций/с | Среднее чтение, мс | Среднее обновление, мс |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 1 | 100 000 | 100 000 | 8 / 8 | 200 000 | 200 000 | 100 000 | 300 000 | 0 | 48 827.11 | 4 096.08 | 3.83 | 3.90 |
| 2 | 100 000 | 100 000 | 8 / 8 | 200 000 | 200 000 | 100 000 | 300 000 | 0 | 47 038.30 | 4 251.85 | 3.60 | 3.76 |
| 3 | 100 000 | 100 000 | 8 / 8 | 200 000 | 200 000 | 100 000 | 300 000 | 0 | 46 909.23 | 4 263.55 | 3.58 | 3.75 |
| **Итого** | **300 000** | **300 000** | 8 / 8 | **600 000** | **600 000** | **300 000** | **900 000** | **0** | среднее **47 591.55**, p95 **48 827.11** | среднее **4 203.83** | — | — |

Дополнительные итоговые показатели из `target/experiment-100k.json` (копия — `docs/arangodb/experiment-100k.json`):

- `completedReads = 300 000` (100 000 × 3 серии);
- `completedUpdates = 300 000` (100 000 × 3 серии);
- `totalOperations = 600 000`;
- `verticesProcessed = 600 000`;
- `traversedEdges = 600 000`, `updatedEdges = 300 000`, `edgesProcessed = 900 000`;
- `failedOperations = 0`;
- `averageLatencyMs = 47 591.55`, `p95LatencyMs = 48 827.11`, `averageOperationsPerSec = 4 203.83`;
- полное время HTTP-вызова, включая создание стенда, warmup и три серии: ~143.4 с.

Это существенно больше требуемого минимума в 100 000 проходов: только чтений-обходов выполнено 300 000, а суммарно обработано 600 000 вершин и 900 000 рёбер при нуле ошибок.

### 7.3 Как воспроизвести эксперимент

```powershell
$h = @{ Authorization = 'Basic ' + [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes('ivanova:pass')) }
$r = Invoke-RestMethod -Method Post `
  -Uri 'http://localhost:8080/api/graph/experiment?reads=100000&updates=100000&threads=8' `
  -Headers $h
$r | ConvertTo-Json -Depth 10
```

## 8. Составная операция: документная и графовая модели ArangoDB

Оформление заказа в CouchDB остаётся исходной документной операцией (проверка `_rev`, атомарное уменьшение свободных мест, embedded order). После неё проекция в ArangoDB выполняется **одним AQL-запросом**, то есть одной транзакцией ArangoDB:

```aql
LET u = (UPSERT {_key:@user} INSERT {_key:@user, externalId:@reader, displayName:@name}
        UPDATE {displayName:@name} IN users RETURN NEW)
LET o = (UPSERT {_key:@key} INSERT MERGE({_key:@key}, @doc)
        UPDATE MERGE(OLD, @doc) IN orders RETURN NEW)
LET p = (UPSERT {_key:@key} INSERT {_key:@key, _from:CONCAT('users/',@user),
        _to:CONCAT('orders/',@key), type:'PURCHASED', createdAt:DATE_NOW()}
        UPDATE {type:'PURCHASED'} IN purchases RETURN NEW)
LET i = (UPSERT {_key:@key} INSERT {_key:@key, kind:'PURCHASE', userId:@user,
        orderId:@key, eventId:@event} UPDATE {kind:'PURCHASE'} IN interactions RETURN NEW)
RETURN {user:u, order:o, purchase:p, interaction:i}
```

В одной составной операции одновременно участвуют документные коллекции (`orders`, `interactions`, `users`) и рёбра графа (`purchases`). Если проекция не удалась, заказ в CouchDB уже сохранён, а операция попадает в `pending` и повторяется через `/api/graph/sync/repair`.

## 9. Синхронизация удаления исходного объекта

Сценарий: удаление события через существующий `DELETE /api/events/{id}`.

1. CouchDB-проверка запрещает удалять событие с заказами (прежнее поведение сохранено).
2. После успешного удаления документа вызывается `GraphService.deleteEvent(id)`.
3. В ArangoDB выполняются: удаление рёбер `views` с `_to == events/<id>`, удаление рёбер `attends` с `_to == events/<id>`, удаление вершины `events/<id>`.
4. При ошибке ArangoDB ключ `delete:event:<id>` сохраняется в pending; `POST /api/graph/sync/repair` повторяет удаление.
5. Интеграционный тест создаёт событие, добавляет просмотр и посещение, удаляет событие и проверяет через ArangoDB, что вершина и оба ребра отсутствуют.
