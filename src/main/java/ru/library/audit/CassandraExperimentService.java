package ru.library.audit;

import com.datastax.oss.driver.api.core.ConsistencyLevel;
import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.ResultSet;
import com.datastax.oss.driver.api.core.cql.Row;
import com.datastax.oss.driver.api.core.cql.SimpleStatement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import ru.library.config.AppProperties;

@Service
@ConditionalOnProperty(prefix = "library.cassandra", name = "enabled", havingValue = "true")
public class CassandraExperimentService {
  private final CqlSession session;
  private final AppProperties props;
  private final CassandraAuditService auditService;
  private final CassandraAuditQueryService queryService;
  private PreparedStatement insertProbe;
  private PreparedStatement readProbe;
  private String keyspace;
  private volatile boolean initialized;

  public CassandraExperimentService(
      @Lazy CqlSession session,
      AppProperties props,
      CassandraAuditService auditService,
      CassandraAuditQueryService queryService) {
    this.session = session;
    this.props = props;
    this.auditService = auditService;
    this.queryService = queryService;
  }

  public CassandraAuditService.ConsistencyExperimentResult runConsistencyExperiment(
      int operations) {
    return runConsistencyExperiment(operations, false);
  }

  public CassandraAuditService.ConsistencyExperimentResult runConsistencyOutageExperiment(
      int operations) {
    return runConsistencyExperiment(operations, true);
  }

  private CassandraAuditService.ConsistencyExperimentResult runConsistencyExperiment(
      int operations, boolean outage) {
    ensureInitialized();
    int ops = Math.max(10, Math.min(operations, 5_000));
    ConsistencyLevel baselineLevel = outage ? ConsistencyLevel.QUORUM : ConsistencyLevel.ALL;
    List<ConsistencyProfile> profiles =
        new ArrayList<>(
            List.of(
                new ConsistencyProfile("QUORUM/ONE", ConsistencyLevel.QUORUM, ConsistencyLevel.ONE),
                new ConsistencyProfile("ONE/ONE", ConsistencyLevel.ONE, ConsistencyLevel.ONE),
                new ConsistencyProfile("ONE/QUORUM", ConsistencyLevel.ONE, ConsistencyLevel.QUORUM),
                new ConsistencyProfile(
                    "QUORUM/QUORUM", ConsistencyLevel.QUORUM, ConsistencyLevel.QUORUM)));
    Collections.shuffle(profiles, new Random(System.nanoTime()));
    List<CassandraAuditService.ConsistencyProfileResult> results = new ArrayList<>(profiles.size());
    for (ConsistencyProfile profile : profiles) {
      warmUpProfile(profile.writeLevel(), profile.readLevel());
      results.add(
          runProfile(
              profile.name(), profile.writeLevel(), profile.readLevel(), baselineLevel, ops));
    }
    return new CassandraAuditService.ConsistencyExperimentResult(
        ops, baselineLevel.name(), results);
  }

  public CassandraAuditService.LoadExperimentResult runLoadExperiment(
      String component, int threads, int requestsPerThread, int pageSize, int hoursBack)
      throws Exception {
    ensureInitialized();
    int safeThreads = Math.max(1, Math.min(threads, 128));
    int safeRequests = Math.max(1, Math.min(requestsPerThread, 10_000));
    int total = safeThreads * safeRequests;
    long[] latenciesNs = new long[total];
    AtomicInteger cursor = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(safeThreads);
    List<Callable<Void>> tasks = new ArrayList<>();
    Instant start = Instant.now();
    for (int i = 0; i < safeThreads; i++) {
      tasks.add(
          () -> {
            for (int j = 0; j < safeRequests; j++) {
              long t0 = System.nanoTime();
              queryService.readErrorsByComponent(component, hoursBack, pageSize, null);
              latenciesNs[cursor.getAndIncrement()] = System.nanoTime() - t0;
            }
            return null;
          });
    }
    long wallNs;
    long executionStart = System.nanoTime();
    try {
      List<Future<Void>> futures = pool.invokeAll(tasks);
      for (Future<Void> future : futures) future.get();
      wallNs = System.nanoTime() - executionStart;
    } finally {
      pool.shutdownNow();
    }
    List<Double> latenciesMs = new ArrayList<>(total);
    for (long latency : latenciesNs) latenciesMs.add(latency / 1_000_000.0);
    latenciesMs.sort(Comparator.naturalOrder());
    double avg = latenciesMs.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
    int p95Index = Math.max(0, (int) Math.ceil(latenciesMs.size() * 0.95) - 1);
    double p95 = latenciesMs.isEmpty() ? 0.0 : latenciesMs.get(p95Index);
    double throughput = wallNs == 0 ? 0.0 : (total * 1_000_000_000.0) / wallNs;
    return new CassandraAuditService.LoadExperimentResult(
        component, safeThreads, safeRequests, total, start, avg, p95, throughput);
  }

  public CassandraAuditService.CompactionInfo readCompactionInfo() {
    ensureInitialized();
    String query =
        "SELECT table_name, compaction "
            + "FROM system_schema.tables WHERE keyspace_name = ? AND table_name IN (?, ?, ?, ?)";
    ResultSet result =
        session.execute(
            SimpleStatement.builder(query)
                .addPositionalValues(
                    keyspace,
                    "api_access_by_component_hour",
                    "api_access_by_endpoint_hour",
                    "api_access_by_status_hour",
                    "api_errors_by_component_hour")
                .setConsistencyLevel(ConsistencyLevel.ONE)
                .build());
    List<CassandraAuditService.TableCompaction> tables = new ArrayList<>();
    for (Row row : result) {
      tables.add(
          new CassandraAuditService.TableCompaction(
              row.getString("table_name"), row.getMap("compaction", String.class, String.class)));
    }
    return new CassandraAuditService.CompactionInfo(keyspace, tables);
  }

  private synchronized void ensureInitialized() {
    if (initialized) return;
    auditService.ensureInitializedForExperiments();
    keyspace = props.cassandra().keyspace();
    insertProbe =
        session.prepare(
            "INSERT INTO "
                + keyspace
                + ".consistency_probe (probe_id, written_at, payload) VALUES (?, ?, ?)");
    readProbe =
        session.prepare(
            "SELECT payload FROM " + keyspace + ".consistency_probe WHERE probe_id = ?");
    initialized = true;
  }

  private CassandraAuditService.ConsistencyProfileResult runProfile(
      String profileName,
      ConsistencyLevel writeLevel,
      ConsistencyLevel readLevel,
      ConsistencyLevel baselineLevel,
      int operations) {
    List<Double> writeLatencies = new ArrayList<>(operations);
    List<Double> readLatencies = new ArrayList<>(operations);
    int writeSuccess = 0;
    int readSuccess = 0;
    int successfulPairs = 0;
    int correctReads = 0;
    int staleReads = 0;
    int missingReads = 0;
    int writeUnavailable = 0;
    int readUnavailable = 0;
    int writeTimeouts = 0;
    int readTimeouts = 0;
    int writeOtherErrors = 0;
    int readOtherErrors = 0;
    long experimentStart = System.nanoTime();
    for (int i = 0; i < operations; i++) {
      String probeId = profileName + "-" + UUID.randomUUID();
      String baselinePayload = "baseline-" + UUID.randomUUID();
      String payload = UUID.randomUUID().toString();
      session.execute(
          insertProbe
              .bind(probeId, Instant.now(), baselinePayload)
              .setConsistencyLevel(baselineLevel));
      boolean writeSucceeded = false;
      long writeStart = System.nanoTime();
      try {
        session.execute(
            insertProbe.bind(probeId, Instant.now(), payload).setConsistencyLevel(writeLevel));
        writeSuccess++;
        writeSucceeded = true;
      } catch (RuntimeException exception) {
        if (isUnavailable(exception)) writeUnavailable++;
        else if (isTimeout(exception)) writeTimeouts++;
        else writeOtherErrors++;
      }
      writeLatencies.add((System.nanoTime() - writeStart) / 1_000_000.0);

      boolean readSucceeded = false;
      long readStart = System.nanoTime();
      try {
        Row row = session.execute(readProbe.bind(probeId).setConsistencyLevel(readLevel)).one();
        if (row != null && payload.equals(row.getString("payload"))) {
          readSuccess++;
          readSucceeded = true;
          correctReads++;
        } else if (row == null) {
          missingReads++;
        } else {
          readSuccess++;
          staleReads++;
        }
      } catch (RuntimeException exception) {
        if (isUnavailable(exception)) readUnavailable++;
        else if (isTimeout(exception)) readTimeouts++;
        else readOtherErrors++;
      }
      readLatencies.add((System.nanoTime() - readStart) / 1_000_000.0);
      if (writeSucceeded && readSucceeded) successfulPairs++;
    }
    double availability = operations == 0 ? 0.0 : (100.0 * successfulPairs) / operations;
    double correctPercent = operations == 0 ? 0.0 : (100.0 * correctReads) / operations;
    double seconds = (System.nanoTime() - experimentStart) / 1_000_000_000.0;
    return new CassandraAuditService.ConsistencyProfileResult(
        profileName,
        operations,
        writeSuccess,
        readSuccess,
        successfulPairs,
        correctReads,
        staleReads,
        missingReads,
        writeUnavailable,
        readUnavailable,
        writeTimeouts,
        readTimeouts,
        writeOtherErrors,
        readOtherErrors,
        availability,
        correctPercent,
        average(writeLatencies),
        average(readLatencies),
        percentile95(writeLatencies),
        percentile95(readLatencies),
        seconds == 0.0 ? 0.0 : (operations * 2.0) / seconds);
  }

  private boolean isUnavailable(Throwable exception) {
    for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
      if (cause.getClass().getSimpleName().contains("Unavailable")) return true;
    }
    return false;
  }

  private boolean isTimeout(Throwable exception) {
    for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
      if (cause.getClass().getSimpleName().contains("Timeout")) return true;
    }
    return false;
  }

  private void warmUpProfile(ConsistencyLevel writeLevel, ConsistencyLevel readLevel) {
    for (int i = 0; i < 100; i++) {
      String probeId = "warmup-" + UUID.randomUUID();
      try {
        session.execute(
            insertProbe.bind(probeId, Instant.now(), "warmup").setConsistencyLevel(writeLevel));
        session.execute(readProbe.bind(probeId).setConsistencyLevel(readLevel));
      } catch (RuntimeException ignored) {
        // Warm-up failures are excluded from measured results.
      }
    }
  }

  private double average(List<Double> values) {
    return values.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
  }

  private double percentile95(List<Double> values) {
    if (values.isEmpty()) return 0.0;
    List<Double> sorted = new ArrayList<>(values);
    sorted.sort(Comparator.naturalOrder());
    int index = Math.max(0, (int) Math.ceil(sorted.size() * 0.95) - 1);
    return sorted.get(index);
  }

  private record ConsistencyProfile(
      String name, ConsistencyLevel writeLevel, ConsistencyLevel readLevel) {}
}
