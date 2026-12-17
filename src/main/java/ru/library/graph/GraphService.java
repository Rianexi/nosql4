package ru.library.graph;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

/** ArangoDB graph projection for library users, events and orders. */
@Service
public class GraphService implements ApplicationRunner {
  private final RestClient http;
  private final ObjectMapper mapper;
  private final Map<String, String> pending = new ConcurrentHashMap<>();
  private static final Logger log = LoggerFactory.getLogger(GraphService.class);
  private volatile boolean schemaReady;
  private static final String DB = "/_db/library_graph";

  public GraphService(
      ObjectMapper mapper,
      @Value("${library.arango.url:http://localhost:8529}") String url,
      @Value("${library.arango.user:root}") String user,
      @Value("${library.arango.password:admin}") String password) {
    this.mapper = mapper;
    HttpClient client =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .version(HttpClient.Version.HTTP_1_1)
            .build();
    this.http =
        RestClient.builder()
            .baseUrl(url)
            .requestFactory(new JdkClientHttpRequestFactory(client))
            .defaultHeaders(h -> h.setBasicAuth(user, password))
            .build();
  }

  @Override
  public void run(ApplicationArguments args) {
    initializeSchema();
  }

  private synchronized void initializeSchema() {
    if (schemaReady) return;
    try {
      create("/_api/database", Map.of("name", "library_graph"), null);
      for (String c :
          new String[] {
            "users", "events", "orders", "interactions", "follows", "views", "purchases", "attends"
          }) {
        create(
            DB + "/_api/collection",
            Map.of(
                "name",
                c,
                "type",
                c.equals("users")
                        || c.equals("events")
                        || c.equals("orders")
                        || c.equals("interactions")
                    ? 2
                    : 3),
            null);
      }
      create(
          DB + "/_api/gharial",
          Map.of(
              "name",
              "social",
              "edgeDefinitions",
              new Object[] {
                Map.of(
                    "collection",
                    "follows",
                    "from",
                    new String[] {"users"},
                    "to",
                    new String[] {"users"}),
                Map.of(
                    "collection",
                    "views",
                    "from",
                    new String[] {"users"},
                    "to",
                    new String[] {"events"}),
                Map.of(
                    "collection",
                    "purchases",
                    "from",
                    new String[] {"users"},
                    "to",
                    new String[] {"orders"}),
                Map.of(
                    "collection",
                    "attends",
                    "from",
                    new String[] {"users"},
                    "to",
                    new String[] {"events"})
              }),
          null);
      create(
          DB + "/_api/index?collection=users",
          Map.of("type", "persistent", "fields", new String[] {"externalId"}, "unique", true),
          null);
      schemaReady = true;
      log.info("ArangoDB graph schema is ready");
    } catch (RuntimeException e) {
      log.error(
          "ArangoDB graph schema initialization failed; CRUD remains available and graph operations will retry initialization",
          e);
    }
  }

  public boolean isReady() {
    return schemaReady;
  }

  private void create(String uri, Object body, Integer ignored) {
    try {
      http.post()
          .uri(uri)
          .contentType(MediaType.APPLICATION_JSON)
          .body(jsonBytes(body))
          .retrieve()
          .toBodilessEntity();
    } catch (org.springframework.web.client.RestClientResponseException e) {
      if (e.getStatusCode().value() != 409) throw e;
    }
  }

  public JsonNode reachable(String user, String types, int depth) {
    validateDepth(depth);
    return query(
        "FOR v, e, p IN 1..@depth OUTBOUND CONCAT('users/', @user) GRAPH 'social' FILTER e.type IN @types RETURN DISTINCT v",
        Map.of("user", userKey(user), "depth", depth, "types", types.split(",")));
  }

  public JsonNode shortest(String from, String to) {
    return query(
        "FOR v, e IN OUTBOUND SHORTEST_PATH CONCAT('users/', @from) TO CONCAT('users/', @to) GRAPH 'social' RETURN {vertex:v, edge:e}",
        Map.of("from", userKey(from), "to", userKey(to)));
  }

  private void validateDepth(int depth) {
    if (depth < 1 || depth > 8)
      throw new ru.library.exception.ValidationException("depth must be between 1 and 8");
  }

  public String userKey(String externalId) {
    try {
      byte[] digest =
          java.security.MessageDigest.getInstance("SHA-256")
              .digest(externalId.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      return java.util.HexFormat.of().formatHex(digest);
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  public void ensureUser(String externalId) {
    String key = userKey(externalId);
    query(
        "UPSERT {_key:@key} INSERT {_key:@key,externalId:@id} UPDATE {} IN users",
        Map.of("key", key, "id", externalId));
  }

  public void follow(String follower, String followed) {
    if (follower.equals(followed))
      throw new ru.library.exception.ValidationException("Self-follow is not allowed");
    ensureUser(follower);
    ensureUser(followed);
    String key = userKey(follower) + "_" + userKey(followed);
    try {
      query(
          "UPSERT {_key:@key} INSERT {_key:@key,_from:CONCAT('users/',@from),_to:CONCAT('users/',@to),type:'FOLLOWS',createdAt:DATE_NOW()} UPDATE {} IN follows",
          Map.of("key", key, "from", userKey(follower), "to", userKey(followed)));
      pending.remove("follow:" + key);
    } catch (RuntimeException e) {
      pending.put("follow:" + key, follower + "\n" + followed);
      log.error("Pending follow projection {}", key, e);
      throw e;
    }
  }

  public void unfollow(String follower, String followed) {
    try {
      query(
          "FOR e IN follows FILTER e._from==CONCAT('users/',@from) AND e._to==CONCAT('users/',@to) REMOVE e IN follows",
          Map.of("from", userKey(follower), "to", userKey(followed)));
      pending.remove("unfollow:" + userKey(follower) + "_" + userKey(followed));
    } catch (RuntimeException e) {
      String key = userKey(follower) + "_" + userKey(followed);
      pending.put("unfollow:" + key, follower + "\n" + followed);
      log.error("Pending unfollow projection {}", key, e);
      throw e;
    }
  }

  public void recordView(String user, String eventId) {
    String pendingKey = "view:" + user + ":" + eventId;
    try {
      ensureUser(user);
      String key = userKey(user) + "_" + eventId;
      query(
          "UPSERT {_key:@key} INSERT {_key:@key,_from:CONCAT('users/',@user),_to:CONCAT('events/',@event),type:'VIEWED',viewCount:1,lastViewedAt:DATE_NOW()} UPDATE {viewCount:OLD.viewCount+1,lastViewedAt:DATE_NOW()} IN views",
          Map.of("key", key, "user", userKey(user), "event", eventId));
      pending.remove(pendingKey);
    } catch (RuntimeException e) {
      pending.put(pendingKey, user + "\n" + eventId);
      log.error("Pending graph view {}:{}", user, eventId, e);
    }
  }

  public void attend(String user, String eventId) {
    String pendingKey = "attend:" + user + ":" + eventId;
    try {
      ensureUser(user);
      String key = userKey(user) + "_" + eventId;
      query(
          "UPSERT {_key:@key} INSERT {_key:@key,_from:CONCAT('users/',@user),_to:CONCAT('events/',@event),type:'ATTENDS',createdAt:DATE_NOW()} UPDATE {} IN attends",
          Map.of("key", key, "user", userKey(user), "event", eventId));
      pending.remove(pendingKey);
    } catch (RuntimeException e) {
      pending.put(pendingKey, user + "\n" + eventId);
      log.error("Pending attend projection {}:{}", user, eventId, e);
      throw e;
    }
  }

  public String viewEdgeKey(String user, String eventId) {
    return userKey(user) + "_" + eventId;
  }

  public String attendEdgeKey(String user, String eventId) {
    return userKey(user) + "_" + eventId;
  }

  public String purchaseEdgeKey(String orderId) {
    return orderId;
  }

  public JsonNode lookupUser(String externalId) {
    return query("FOR u IN users FILTER u.externalId==@id RETURN u", Map.of("id", externalId));
  }

  public JsonNode edgeExists(String collection, String key) {
    if (!java.util.Set.of("follows", "views", "attends", "purchases").contains(collection))
      throw new IllegalArgumentException("Unsupported edge collection");
    return query(
        "RETURN DOCUMENT(CONCAT(@collection,'/',@key)) != null",
        Map.of("collection", collection, "key", key));
  }

  public JsonNode vertexExists(String collection, String key) {
    if (!java.util.Set.of("users", "events", "orders", "interactions").contains(collection))
      throw new IllegalArgumentException("Unsupported vertex collection");
    return query(
        "RETURN DOCUMENT(CONCAT(@collection,'/',@key)) != null",
        Map.of("collection", collection, "key", key));
  }

  public void repairDeletes() {
    for (String id : pending.keySet().stream().filter(k -> k.startsWith("delete:event:")).toList())
      deleteEvent(id.substring("delete:event:".length()));
    for (String id : pending.keySet().stream().filter(k -> k.startsWith("view:")).toList())
      retryPair(id, pending.get(id), true);
    for (String id : pending.keySet().stream().filter(k -> k.startsWith("attend:")).toList())
      retryPair(id, pending.get(id), false);
    for (String id :
        pending.keySet().stream()
            .filter(k -> k.startsWith("follow:") || k.startsWith("unfollow:"))
            .toList()) {
      String[] p = pending.get(id).split("\n", 2);
      if (p.length != 2) continue;
      if (id.startsWith("follow:")) follow(p[0], p[1]);
      else unfollow(p[0], p[1]);
    }
  }

  private void retryPair(String pendingKey, String pair, boolean view) {
    if (pair == null) return;
    String[] p = pair.split("\n", 2);
    if (p.length != 2) return;
    if (view) recordView(p[0], p[1]);
    else attend(p[0], p[1]);
  }

  public void projectEvent(String id, Object event) {
    try {
      query(
          "UPSERT {_key:@id} INSERT MERGE({_key:@id, externalId:@id}, @doc) UPDATE MERGE(OLD,@doc) IN events RETURN NEW",
          Map.of("id", id, "doc", mapper.valueToTree(event)));
      pending.remove("event:" + id);
    } catch (RuntimeException e) {
      pending.put("event:" + id, e.toString());
      log.error("Pending graph event projection {}", id, e);
    }
  }

  public void projectOrder(String orderId, String eventId, Object order) {
    try {
      ru.library.model.Order model = (ru.library.model.Order) order;
      String userKey = userKey(model.readerCard());
      String q =
          "LET u = (UPSERT {_key:@user} INSERT {_key:@user,externalId:@reader,displayName:@name} "
              + "UPDATE {displayName:@name} IN users RETURN NEW) "
              + "LET o = (UPSERT {_key:@key} INSERT MERGE({_key:@key},@doc) "
              + "UPDATE MERGE(OLD,@doc) IN orders RETURN NEW) "
              + "LET p = (UPSERT {_key:@key} INSERT {_key:@key,_from:CONCAT('users/',@user),"
              + "_to:CONCAT('orders/',@key),type:'PURCHASED',createdAt:DATE_NOW()} "
              + "UPDATE {type:'PURCHASED'} IN purchases RETURN NEW) "
              + "LET i = (UPSERT {_key:@key} INSERT {_key:@key,kind:'PURCHASE',userId:@user,"
              + "orderId:@key,eventId:@event} UPDATE {kind:'PURCHASE'} IN interactions RETURN NEW) "
              + "RETURN {user:u,order:o,purchase:p,interaction:i}";
      query(
          q,
          Map.of(
              "key",
              orderId,
              "doc",
              mapper.valueToTree(order),
              "user",
              userKey,
              "reader",
              model.readerCard(),
              "name",
              model.readerName(),
              "event",
              eventId));
      pending.remove("order:" + orderId);
    } catch (RuntimeException e) {
      pending.put("order:" + orderId, e.toString());
      log.error("Pending graph order projection {}", orderId, e);
    }
  }

  public JsonNode explain(String user) {
    return explain(user, true);
  }

  public JsonNode explain(String user, boolean withIndex) {
    String q =
        withIndex
            ? "FOR u IN users FILTER u.externalId == @id RETURN u"
            : "FOR u IN users FILTER u.displayName == @id RETURN u";
    return http.post()
        .uri(DB + "/_api/explain")
        .contentType(MediaType.APPLICATION_JSON)
        .body(jsonBytes(Map.of("query", q, "bindVars", Map.of("id", user))))
        .retrieve()
        .body(JsonNode.class);
  }

  public JsonNode profile(String user, boolean withIndex) {
    String q =
        withIndex
            ? "FOR u IN users FILTER u.externalId == @id LIMIT 1 RETURN u._key"
            : "FOR u IN users FILTER u.displayName == @id LIMIT 1 RETURN u._key";
    return http.post()
        .uri(DB + "/_api/cursor")
        .contentType(MediaType.APPLICATION_JSON)
        .body(
            jsonBytes(
                Map.of(
                    "query",
                    q,
                    "bindVars",
                    Map.of("id", user),
                    "options",
                    Map.of("profile", true))))
        .retrieve()
        .body(JsonNode.class);
  }

  public JsonNode performance(int reads, int updates) {
    return performance(reads, updates, 8);
  }

  public JsonNode performance(int reads, int updates, int threads) {
    if (reads < 0 || reads > 1_000_000 || updates < 0 || updates > 1_000_000)
      throw new ru.library.exception.ValidationException(
          "reads and updates must be between 0 and 1000000");
    if (threads < 1 || threads > 64)
      throw new ru.library.exception.ValidationException("threads must be between 1 and 64");
    if (reads + updates == 0)
      throw new ru.library.exception.ValidationException("reads or updates must be positive");
    String run = UUID.randomUUID().toString().replace("-", "");
    BenchGraph bench = seedBenchmark(run);
    int warmupReads = Math.min(reads, 200);
    int warmupUpdates = Math.min(updates, 200);
    if (warmupReads + warmupUpdates > 0)
      runWorkload(bench, "warmup", warmupReads, warmupUpdates, Math.min(threads, 4));
    List<Map<String, Object>> samples = new ArrayList<>();
    long vertices = 0, traversed = 0, updated = 0, completedReads = 0, completedUpdates = 0;
    long failed = 0;
    for (int series = 0; series < 3; series++) {
      Map<String, Object> sample =
          runWorkload(bench, "run-" + (series + 1), reads, updates, threads);
      samples.add(sample);
      vertices += ((Number) sample.get("verticesProcessed")).longValue();
      traversed += ((Number) sample.get("traversedEdges")).longValue();
      updated += ((Number) sample.get("updatedEdges")).longValue();
      completedReads += ((Number) sample.get("completedReads")).longValue();
      completedUpdates += ((Number) sample.get("completedUpdates")).longValue();
      failed += ((Number) sample.get("failedOperations")).longValue();
    }
    double avg =
        samples.stream()
            .mapToDouble(s -> ((Number) s.get("latencyMs")).doubleValue())
            .average()
            .orElse(0);
    double p95 =
        samples.stream()
            .mapToDouble(s -> ((Number) s.get("latencyMs")).doubleValue())
            .sorted()
            .skip(2)
            .findFirst()
            .orElse(avg);
    double throughput =
        samples.stream()
            .mapToDouble(s -> ((Number) s.get("operationsPerSec")).doubleValue())
            .average()
            .orElse(0);
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("warmupRuns", 1);
    result.put("measuredRuns", 3);
    result.put("readsPerRun", reads);
    result.put("updatesPerRun", updates);
    result.put("threadsPerSide", threads);
    result.put("completedReads", completedReads);
    result.put("completedUpdates", completedUpdates);
    result.put("totalOperations", completedReads + completedUpdates);
    result.put("failedOperations", failed);
    result.put("verticesProcessed", vertices);
    result.put("traversedEdges", traversed);
    result.put("updatedEdges", updated);
    result.put("edgesProcessed", traversed + updated);
    result.put("averageLatencyMs", avg);
    result.put("p95LatencyMs", p95);
    result.put("averageOperationsPerSec", throughput);
    result.put("runs", samples);
    return mapper.valueToTree(result);
  }

  private record BenchGraph(String[] readers, String[] writers) {}

  private BenchGraph seedBenchmark(String run) {
    int readerCount = 200;
    int writerCount = 1000;
    String prefix = "bench-" + run + "-";
    seedUsers(prefix, "reader-", readerCount);
    seedUsers(prefix, "mid-", readerCount);
    seedUsers(prefix, "leaf-", readerCount);
    seedUsers(prefix, "writer-", writerCount);
    seedFollows(prefix, "reader-", "mid-", readerCount);
    seedFollows(prefix, "mid-", "leaf-", readerCount);
    String[] readers = new String[readerCount];
    String[] writers = new String[writerCount];
    for (int i = 0; i < readerCount; i++) readers[i] = prefix + "reader-" + i;
    for (int i = 0; i < writerCount; i++) writers[i] = prefix + "writer-" + i;
    return new BenchGraph(readers, writers);
  }

  private void seedUsers(String prefix, String role, int count) {
    query(
        "FOR i IN 0..@last LET k = CONCAT(@prefix,@role,i) "
            + "INSERT {_key:k,externalId:k} INTO users OPTIONS {ignoreErrors:true}",
        Map.of("last", count - 1, "prefix", prefix, "role", role));
  }

  private void seedFollows(String prefix, String fromRole, String toRole, int count) {
    query(
        "FOR i IN 0..@last "
            + "LET from = CONCAT(@prefix,@fromRole,i) "
            + "LET to = CONCAT(@prefix,@toRole,i) "
            + "INSERT {_key:CONCAT(from,'_',to),_from:CONCAT('users/',from),"
            + "_to:CONCAT('users/',to),type:'FOLLOWS',createdAt:DATE_NOW()} "
            + "INTO follows OPTIONS {ignoreErrors:true}",
        Map.of("last", count - 1, "prefix", prefix, "fromRole", fromRole, "toRole", toRole));
  }

  private Map<String, Object> runWorkload(
      BenchGraph bench, String label, int reads, int updates, int threads) {
    AtomicLong vertices = new AtomicLong();
    AtomicLong traversedEdges = new AtomicLong();
    AtomicLong updatedEdges = new AtomicLong();
    AtomicLong failed = new AtomicLong();
    AtomicLong readLatencyNanos = new AtomicLong();
    AtomicLong updateLatencyNanos = new AtomicLong();
    AtomicLong readOps = new AtomicLong();
    AtomicLong updateOps = new AtomicLong();
    AtomicInteger nextRead = new AtomicInteger();
    AtomicInteger nextUpdate = new AtomicInteger();
    int readThreads = reads == 0 ? 0 : Math.min(threads, reads);
    int updateThreads = updates == 0 ? 0 : Math.min(threads, updates);
    ExecutorService pool =
        Executors.newFixedThreadPool(
            Math.max(1, readThreads + updateThreads),
            r -> {
              Thread t = new Thread(r, "graph-bench");
              t.setDaemon(true);
              return t;
            });
    CountDownLatch ready = new CountDownLatch(readThreads + updateThreads);
    CountDownLatch go = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>();
    for (int t = 0; t < readThreads; t++) {
      futures.add(
          pool.submit(
              () -> {
                await(ready, go);
                int i;
                while ((i = nextRead.getAndIncrement()) < reads) {
                  String reader = bench.readers()[i % bench.readers().length];
                  long started = System.nanoTime();
                  try {
                    JsonNode visited =
                        query(
                            "FOR v, e, p IN 1..2 OUTBOUND CONCAT('users/',@user) GRAPH 'social' "
                                + "FILTER e.type IN @types RETURN v._key",
                            Map.of("user", reader, "types", new String[] {"FOLLOWS"}));
                    readLatencyNanos.addAndGet(System.nanoTime() - started);
                    long n = visited.size();
                    vertices.addAndGet(n);
                    traversedEdges.addAndGet(n);
                    readOps.incrementAndGet();
                  } catch (RuntimeException e) {
                    failed.incrementAndGet();
                    log.warn("Benchmark read failed: {}", e.getMessage());
                  }
                }
              }));
    }
    for (int t = 0; t < updateThreads; t++) {
      futures.add(
          pool.submit(
              () -> {
                await(ready, go);
                int i;
                while ((i = nextUpdate.getAndIncrement()) < updates) {
                  int writerCount = bench.writers().length;
                  int fromIdx = i % writerCount;
                  int offset = 1 + (i / writerCount) % (writerCount - 1);
                  int toIdx = (fromIdx + offset) % writerCount;
                  String from = bench.writers()[fromIdx];
                  String to = bench.writers()[toIdx];
                  String key = from + "_" + to;
                  long started = System.nanoTime();
                  try {
                    JsonNode written =
                        query(
                            "UPSERT {_key:@key} INSERT {_key:@key,_from:CONCAT('users/',@from),"
                                + "_to:CONCAT('users/',@to),type:'FOLLOWS',createdAt:DATE_NOW()} "
                                + "UPDATE {updatedAt:DATE_NOW()} IN follows RETURN NEW._key",
                            Map.of("key", key, "from", from, "to", to));
                    updateLatencyNanos.addAndGet(System.nanoTime() - started);
                    if (!written.isEmpty()) updatedEdges.incrementAndGet();
                    else failed.incrementAndGet();
                    updateOps.incrementAndGet();
                  } catch (RuntimeException e) {
                    failed.incrementAndGet();
                    log.warn("Benchmark update failed: {}", e.getMessage());
                  }
                }
              }));
    }
    try {
      ready.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    long start = System.nanoTime();
    go.countDown();
    for (Future<?> future : futures) {
      try {
        future.get();
      } catch (Exception e) {
        log.warn("Benchmark worker failed: {}", e.toString());
      }
    }
    long elapsed = System.nanoTime() - start;
    pool.shutdown();
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("run", label);
    result.put("reads", reads);
    result.put("updates", updates);
    result.put("readThreads", readThreads);
    result.put("updateThreads", updateThreads);
    result.put("completedReads", readOps.get());
    result.put("completedUpdates", updateOps.get());
    result.put("verticesProcessed", vertices.get());
    result.put("traversedEdges", traversedEdges.get());
    result.put("updatedEdges", updatedEdges.get());
    result.put("edgesProcessed", traversedEdges.get() + updatedEdges.get());
    result.put("failedOperations", failed.get());
    result.put("latencyMs", elapsed / 1_000_000.0);
    result.put("operationsPerSec", (reads + updates) / (elapsed / 1_000_000_000.0));
    result.put(
        "averageReadLatencyMs",
        readOps.get() == 0 ? 0 : (readLatencyNanos.get() / 1_000_000.0) / readOps.get());
    result.put(
        "averageUpdateLatencyMs",
        updateOps.get() == 0 ? 0 : (updateLatencyNanos.get() / 1_000_000.0) / updateOps.get());
    return result;
  }

  private void await(CountDownLatch ready, CountDownLatch go) {
    ready.countDown();
    try {
      go.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  public void deleteEvent(String id) {
    try {
      query(
          "FOR e IN views FILTER e._to==CONCAT('events/',@id) REMOVE e IN views", Map.of("id", id));
      query(
          "FOR e IN attends FILTER e._to==CONCAT('events/',@id) REMOVE e IN attends",
          Map.of("id", id));
      query("REMOVE @id IN events", Map.of("id", id));
      pending.remove("delete:event:" + id);
    } catch (RuntimeException e) {
      pending.put("delete:event:" + id, e.toString());
      log.error("Pending graph deletion for event {}", id, e);
    }
  }

  public JsonNode pendingSync() {
    return mapper.valueToTree(pending);
  }

  private JsonNode query(String q, Map<String, Object> bind) {
    if (!schemaReady) initializeSchema();
    if (!schemaReady) throw new IllegalStateException("ArangoDB graph schema is unavailable");
    return http.post()
        .uri(DB + "/_api/cursor")
        .contentType(MediaType.APPLICATION_JSON)
        .body(jsonBytes(Map.of("query", q, "bindVars", bind)))
        .retrieve()
        .body(JsonNode.class)
        .path("result");
  }

  private byte[] jsonBytes(Object value) {
    try {
      return mapper.writeValueAsBytes(value);
    } catch (java.io.IOException e) {
      throw new IllegalStateException("Cannot encode ArangoDB request", e);
    }
  }
}
