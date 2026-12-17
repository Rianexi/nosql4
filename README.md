# nosql3 — лабораторная работа №3

## Лабораторная работа №4: графовая проекция ArangoDB

Запустите `docker compose up -d`, затем приложение. ArangoDB доступна на `localhost:8529` (root/admin). Spring на старте создаёт `library_graph`, вершины `users/events/orders/interactions`, рёбра `follows/views/purchases/attends`, named graph `social` и persistent index по `users.externalId`.

Графовые маршруты (Basic Auth, manager):

- `GET /api/graph/reachable/{user}?types=FOLLOWS,VIEWED&depth=3` — достижимые вершины по разрешённым типам рёбер.
- `GET /api/graph/shortest?from=loginA&to=loginB` — кратчайший путь.
- `POST|DELETE /api/graph/follows/{login}` — подписаться на пользователя / отписаться от него.
- `POST /api/graph/attends/{eventId}` — отметить посещение; открытие `GET /api/events/{id}` записывает просмотр текущего login.
- `GET /api/graph/explain?user=...` и `/api/graph/explain/compare?user=...` — план с persistent index и сравнение с collection scan.
- `GET /api/graph/profile?user=...` — PROFILE обоих запросов: `scannedIndex`, `scannedFull`, `executionTime` и фазы выполнения.
- `POST /api/graph/experiment?reads=100000&updates=100000&threads=8` — warmup и три измерительные серии с одновременным чтением-обходом и UPSERT связей; лимит 1 000 000 операций на сторону, `threads` 1–64.
- `GET /api/graph/status`, `GET /api/graph/sync/pending`, `POST /api/graph/sync/repair` — состояние графа, очередь несинхронизированных объектов и повторная проекция.

Подробный отчёт с результатами EXPLAIN/PROFILE на 101 722 пользователях и экспериментом на 100 000 чтений + 100 000 обновлений в каждой из трёх серий: [docs/arangodb-lab-results.md](docs/arangodb-lab-results.md).

Параметры подключения: `ARANGO_URL`, `ARANGO_USER`, `ARANGO_PASSWORD`. Профиль читателя идентифицируется стабильным SHA-256 ключом от исходного `readerCard`; заказы одного читателя связаны с одной вершиной пользователя.

Приложение заявок библиотеки: Java 17+, Spring Boot, CouchDB, Etcd и Cassandra.
CRUD API, интерфейс, временные заявки, настройки и счётчики из первых лабораторных сохранены.

## Запуск

Требуются JDK 17 или новее, Maven и Docker Compose.

```shell
docker compose up -d
docker exec library-cassandra-1 nodetool status
mvn spring-boot:run
```

Интерфейс: http://localhost:8080. Пользователи: `ivanova / pass`, `petrov / pass`.
API использует HTTP Basic. CouchDB: http://localhost:5984/_utils/,
второй узел: http://localhost:5985/_utils/, учётная запись `admin / admin`.
Etcd: `localhost:2379`. Cassandra: `localhost:9042` (кластер из трёх узлов,
внешние порты 9042/9043/9044). Эти учётные записи и адреса предназначены
для локальной лабораторной.

При запуске Java-код создаёт базы, устанавливает функции валидации и view,
создаёт индексы, выполняет миграцию и настраивает четыре постоянных задания
репликации: `events` и `orders` в обе стороны. Дополнительные скрипты не нужны.
Данные CouchDB и Etcd сохраняются в Docker volumes.

Настройки Spring можно переопределить через переменные окружения:
`LIBRARY_COUCH_URL`, `LIBRARY_COUCH_USER`, `LIBRARY_COUCH_PASSWORD`, `ETCD_ENDPOINT`,
`LIBRARY_CASSANDRA_ENABLED`, `LIBRARY_CASSANDRA_KEYSPACE`,
`CASSANDRA_CONTACT_POINTS`, `CASSANDRA_PORT`, `CASSANDRA_LOCAL_DATACENTER`,
`CASSANDRA_DATACENTER` (по умолчанию `datacenter1`, как в образе Cassandra).
Для запуска без второго узла: `--library.couch.replication.enabled=false`.
Адреса репликации `library.couch.replication.source` и `.target` должны быть
доступны из контейнеров; по умолчанию это `http://couchdb:5984` и
`http://couchdb-replica:5984`.

## Cassandra: журнал REST-обращений (wide-column)

Для лабораторной №3 приложение пишет журнал обращений к REST API в Cassandra.
Размер временного бакета — один час, запись выполняется с `QUORUM`, чтение — с `ONE`.

### Схема таблиц (денормализация под запросы)

- `api_access_by_component_hour` — запросы компонента (partition: `component + bucket_start`).
- `api_errors_by_component_hour` — ошибки компонента (обязательный запрос «последние ошибки»).
- `api_access_by_endpoint_hour` — запросы endpoint.
- `api_access_by_status_hour` — запросы по HTTP-статусу.

Во всех таблицах clustering-колонки:
`event_time DESC, request_id DESC`, что даёт сортировку по убыванию времени
без `ALLOW FILTERING`.

Таблицы создаются приложением автоматически в keyspace
`library.cassandra.keyspace` (по умолчанию `library_audit`) с
`replication_factor = 3` и `TimeWindowCompactionStrategy` (окно 1 час).
Дата-центр keyspace задаётся через `CASSANDRA_DATACENTER` и должен совпадать
с `system.local.data_center` в Cassandra. Проверяйте, что все три узла имеют
состояние `UN` до запуска приложения; Cassandra не может достичь RF=3, если
узел не вошёл в ring, даже если контейнер запущен.

### API журнала

| Маршрут | Назначение |
|---|---|
| `GET /api/audit/component` | Лента запросов компонента |
| `GET /api/audit/errors` | Последние ошибки заданного компонента |
| `GET /api/audit/endpoint` | Лента запросов endpoint |
| `GET /api/audit/status` | Лента запросов по HTTP-коду |

Общие параметры чтения:
- `hoursBack` — окно часов назад (по умолчанию 24);
- `pageSize` — размер страницы;
- `pageToken` — токен следующей страницы.

Ответ содержит `items` (отсортированы от новых к старым) и `nextPageToken`.

## Эксперименты Cassandra

Маршруты в `GET/POST /api/experiments/cassandra/*`:

- `POST /api/experiments/cassandra/consistency?operations=200` —
  сравнение профилей `QUORUM/ONE`, `ONE/ONE`, `QUORUM/QUORUM` по доступности,
  средней задержке и p95.
- `POST /api/experiments/cassandra/load?component=EventController&threads=16&requestsPerThread=200` —
  нагрузочный прогон обязательного запроса по ошибкам компонента; метрики:
  throughput, средняя задержка, p95.
- `GET /api/experiments/cassandra/compaction` —
  конфигурация compaction по таблицам журнала.

### Воспроизводимый большой прогон и фактический отчёт

Запустите Docker Desktop и приложение, затем из PowerShell выполните:

```powershell
$env:LAB_HTTP_USER = 'ivanova'
$env:LAB_HTTP_PASSWORD = 'pass'
./scripts/run-cassandra-lab.ps1
```

По умолчанию сценарий отправляет 100 000 API-запросов, делает 5 000 парных
операций на профиль согласованности, 32 000 чтений ошибок, сравнивает `tablestats`
до/после major compaction и проводит остановку/возврат узла с `nodetool repair`.
В консоли отображается счётчик выполнения каждой пачки и итоговые метрики всех
этапов. Для каждой пачки сохраняется CSV `requests-batch-XX.csv` с отдельной
строкой на запрос, ожидаемым/полученным HTTP-кодом, задержкой и ошибкой.
Сценарий проверяет, что один узел выключен во время записи, затем возвращается
в состояние `UN`, и проверяет наличие контрольного события после repair. Он
временно отключает autocompaction только для error-таблицы и включает её обратно
даже при ошибке.

Результаты каждого прогона сохраняются в новом каталоге
`target/cassandra-lab-<timestamp>/`: Markdown-отчёт, JSON-метрики и исходный вывод
`nodetool`. Перед использованием сценария проверьте его параметры в файле.
Для отдельной контролируемой проверки восстановления локальной реплики выполните
`./scripts/run-cassandra-repair-check.ps1`: скрипт сравнит локальные SSTable узла 3
до и после repair, а также сохранит CQL trace и JSON рядом с артефактами прогона.

### Выгрузить журнал REST-запросов

Чтобы просмотреть отдельные обращения, задайте `LAB_HTTP_USER` и
`LAB_HTTP_PASSWORD`, затем выполните:

```powershell
./scripts/export-cassandra-audit.ps1 -Component EventController -HoursBack 24 -Limit 100000
```

Скрипт проходит все страницы API и сохраняет CSV (по умолчанию в `target/`),
который можно открыть в Excel. В CSV есть время, метод, путь, HTTP-статус,
задержка, текст ошибки и request ID. Рядом создаётся JSON-манифест с количеством
выгруженных строк. `Limit` можно увеличить, если нужен более длинный интервал.

Результаты фактического большого прогона, числовые сравнения и ограничения
стенда собраны в [docs/cassandra-lab-results.md](docs/cassandra-lab-results.md).
Проверка реализации и требований — в [docs/cassandra-lab-audit.md](docs/cassandra-lab-audit.md).

## Модель хранения

В базе `events` один документ соответствует событию:

```json
{
  "_id": "event-id",
  "_rev": "3-...",
  "kind": "event",
  "schemaVersion": 2,
  "data": {
    "id": "event-id",
    "title": "Лекция",
    "type": "LECTURE",
    "status": "OPEN"
  },
  "history": [
    {"user": "ivanova", "at": "2026-11-04T13:00:00Z", "action": "CREATE", "status": "OPEN"}
  ],
  "lastModified": {"user": "ivanova", "at": "2026-11-04T13:00:00Z", "action": "CREATE", "status": "OPEN"},
  "orders": []
}
```

Пример сокращён: `data` также содержит дату события, зал, места, цену и описание.
`history` хранит каждое изменение, а не только переходы статуса.
Автор берётся из Spring Security; системные операции записываются как `system`.
Дата изменения хранится в UTC в формате ISO 8601.

Связанная коллекция — база `orders`, связь `data.eventId → events._id`.
Для атомарного оформления заказа заказ и остаток мест сохраняются одним PUT
документа события с проверкой `_rev`. Затем обновляется отдельный документ заказа.
Событие является источником истины: старый API заказов читает его встроенные заказы.
Если запись связанного документа не удалась, ошибка журналируется; проекция
восстанавливается при запуске или через `POST /api/documents/repair-related`.
Таким образом, сбой второй записи не теряет заказ и не возвращает проданное место.
Повторная отмена не увеличивает остаток повторно. Событие с заказами удалить нельзя.

## API первой лабораторной

| Маршрут | Назначение |
|---|---|
| `GET, POST /api/events` | Список и создание событий |
| `GET, PUT, DELETE /api/events/{id}` | Чтение, изменение, удаление |
| `GET /api/events/{id}/held` | Временно занятые места |
| `GET, POST /api/orders` | Список и оформление заказов; фильтр `eventId` |
| `GET /api/orders/{id}` | Заказ |
| `POST /api/orders/{id}/cancel` | Отмена заказа |
| `/api/drafts` | Временные заявки с lease, продлением и удалением |
| `/api/settings/me` | Настройки пользователя |
| `/api/admin/keys`, `/api/admin/status` | Состояние Etcd |

Старый PUT события принимает числовой `If-Match` из поля `revision` ответа
первой лабораторной. Число соответствует поколению CouchDB-ревизии.
Фактическая запись в CouchDB всегда передаёт полную `_rev`; параллельная
запись приводит к HTTP 409. Новый `PUT /api/documents/events/{id}` принимает
полную строку `_rev` в `If-Match`. Для получения документа с историей,
метаданными и списком конфликтующих ветвей: `GET /api/documents/events/{id}`.

Приложение оформляет заказы на основном узле. Реплика асинхронна и не служит
вторым независимым пунктом продажи: при автономной продаже на двух узлах
CouchDB не обеспечивает глобальную транзакцию остатков мест.

## Поиск, сортировка и пагинация

`POST /api/documents/search` принимает Mango-запрос. Например:

```json
{
  "selector": {
    "data.type": "LECTURE",
    "lastModified.at": {"$gte": "2026-01-01T00:00:00Z", "$lt": "2028-01-01T00:00:00Z"}
  },
  "sort": [{"data.type": "asc"}, {"lastModified.at": "asc"}],
  "limit": 10,
  "use_index": ["by-type-date", "by-type-date"]
}
```

Ответ содержит `docs` и `bookmark`. Для следующей страницы передайте полученный
`bookmark` с теми же условиями и сортировкой. Допустимый размер страницы — 1–1000,
по умолчанию 25. Доступен Mango `skip`, но для последовательного просмотра
предпочтителен bookmark.

Поиск по вложенной истории:

```json
{
  "selector": {
    "history": {"$elemMatch": {"user": "ivanova", "action": "ORDER_CREATE"}}
  },
  "limit": 25
}
```

`$elemMatch` требует совпадения пользователя и действия в одной записи истории.
Этот запрос не покрывается индексом типа/даты и может сканировать документы.
`GET /api/documents/events/{id}/related` возвращает документы связанной коллекции
по индексу `data.eventId` (до 1000 документов).

## Индекс и исследование _explain

В базе `events` создаётся JSON Mango-индекс `by-type-date` на полях
`data.type`, `lastModified.at`. Передайте тот же запрос в
`POST /api/documents/explain` для получения плана CouchDB.

Интеграционный тест проверяет `index.name == by-type-date`; полный результат
записывается в `target/explain.json`. Сохранённый пример находится в
`docs/explain.json`. Равенство по первому полю и диапазон по второму позволяют
ограничить чтение диапазоном индекса. Порядок `sort` соответствует порядку полей
индекса. `_explain` показывает план, а не измерение времени выполнения;
для измерений можно добавить `execution_stats: true` к Mango-запросу.

## MapReduce, валидация и миграция

`GET /api/documents/analytics/user-actions` вызывает
`events/_design/lab/_view/user_actions?group=true`.
Map испускает `emit([user, action], 1)` для каждой записи истории события,
reduce `_sum` считает действия каждого пользователя. Заказы уже учтены в
истории событий; обновление их проекции повторно в статистику не попадает.
Удалённые события больше не участвуют в view.

`src/main/resources/couchdb/validate.js` устанавливается как `validate_doc_update`
в обе базы. Он проверяет схему, метаданные, соответствие id, допустимость мест,
заказов и баланс проданных мест. Невалидный прямой PUT в CouchDB получает 403;
через приложение ошибка валидации возвращается как 422.

Существующие документы CouchDB с полем `data` и без `schemaVersion: 2`
получают версию схемы, `lastModified` и запись `MIGRATE` в историю.
Миграция запускается при старте и через `POST /api/documents/migrate`.
Повторный запуск пропускает документы версии 2 и не меняет их `_rev`.
Интеграционный тест проверяет это на настоящем документе старой структуры.
Для переноса данных первой работы запустите старый PostgreSQL и приложение
с параметром `--library.migration.postgres-url=jdbc:postgresql://localhost:5433/library`.
Java-импортёр читает события и их заказы в согласованном снимке, сохраняет прежние id
и остатки мест, а затем восстанавливает связанную коллекцию. Исходная база читается
без изменения. Повторный импорт пропускает уже существующие id, поэтому не затирает
последующие изменения в CouchDB. Пользователь и пароль по умолчанию — `library`;
переопределяются параметрами `library.migration.postgres-user` и `.postgres-password`.
После импорта PostgreSQL приложению больше не требуется.

## Кэш в Etcd

Mango-поиск кэшируется в существующем key-value-хранилище с lease TTL 30 секунд.
Ключ `/library/couch-cache/{hash}` зависит от запроса и `update_seq` базы.
Любая запись, удаление или поступившая репликация меняет последовательность,
поэтому следующие запросы не используют старый кэш. Старые записи удаляются
по TTL. Проверка последовательности требует короткого GET метаданных CouchDB,
но позволяет не выполнять повторно сам Mango-запрос.
При одновременном чтении и записи ответ соответствует моменту чтения;
кэш не превращает поиск в транзакцию со всеми последующими изменениями.

Etcd также продолжает обслуживать временные заявки, настройки, watch и счётчики.
Локальный Caffeine-кэш настроек первой работы сохранён.

## Проверки и стиль Java

После запуска контейнеров:

```shell
mvn spotless:check test
mvn package
```

`OrderServiceConcurrencyTest`: 50 конкурентных попыток на 10 мест — без перепродажи.
`DocumentApiTest`: CRUD, конфликт полной `_rev`, индекс и `_explain`, bookmark,
вложенный поиск, кэш и его инвалидация, связанные заказы, повторная отмена,
MapReduce, отклонение невалидного документа, реальная репликация и повторяемая миграция.
Тесты используют запущенные CouchDB и Etcd, создают данные с уникальными id.
Применить единый Java-стиль: `mvn spotless:apply`.

