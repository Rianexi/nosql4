package ru.library.audit;

import com.datastax.oss.driver.api.core.ConsistencyLevel;
import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.BoundStatement;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.ResultSet;
import com.datastax.oss.driver.api.core.cql.Row;
import com.datastax.oss.driver.api.core.cql.SimpleStatement;
import com.datastax.oss.driver.api.core.cql.Statement;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import ru.library.config.AppProperties;
import ru.library.exception.CassandraUnavailableException;
import ru.library.exception.ValidationException;

@Service
@ConditionalOnProperty(prefix = "library.cassandra", name = "enabled", havingValue = "true")
public class CassandraAuditService {
  private static final Logger log = LoggerFactory.getLogger(CassandraAuditService.class);
  private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z][A-Za-z0-9_]*");
  private static final int MAX_HOURS_BACK = 24 * 14;

  private final CqlSession session;
  private final AppProperties props;
  private final AuditPageTokenCodec pageTokenCodec;
  private PreparedStatement insertByComponent;
  private PreparedStatement insertByEndpoint;
  private PreparedStatement insertByStatus;
  private PreparedStatement insertErrorByComponent;
  private PreparedStatement insertProjectionRepair;
  private PreparedStatement selectProjectionRepairs;
  private PreparedStatement deleteProjectionRepair;
  private PreparedStatement updateProjectionRepair;
  private String keyspace;
  private String datacenter;

  public CassandraAuditService(@Lazy CqlSession session, ObjectMapper mapper, AppProperties props) {
    this.session = session;
    this.props = props;
    this.pageTokenCodec = new AuditPageTokenCodec(mapper);
  }

  private volatile boolean initialized;

  synchronized void ensureInitializedForExperiments() {
    ensureInitialized();
  }

  private synchronized void ensureInitialized() {
    if (initialized) {
      return;
    }
    keyspace = props.cassandra().keyspace();
    datacenter = props.cassandra().datacenter();
    if (keyspace == null || !IDENTIFIER.matcher(keyspace).matches()) {
      throw new ValidationException(
          "library.cassandra.keyspace должен содержать только [A-Za-z0-9_]");
    }
    if (datacenter == null || !IDENTIFIER.matcher(datacenter).matches()) {
      throw new ValidationException(
          "library.cassandra.datacenter должен содержать только [A-Za-z0-9_]");
    }
    if (props.cassandra().bucketHours() != 1) {
      throw new ValidationException("library.cassandra.bucket-hours должен быть равен 1");
    }
    try {
      createSchema();
      prepareStatements();
      initialized = true;
    } catch (RuntimeException exception) {
      throw new CassandraUnavailableException(
          "Cassandra недоступна: проверьте контактные точки и состояние кластера", exception);
    }
  }

  public void logRequest(
      String component,
      String endpoint,
      String method,
      String path,
      String username,
      int status,
      long durationMs,
      String error) {
    try {
      ensureInitialized();
    } catch (RuntimeException exception) {
      log.warn("Cassandra audit initialization failed: {}", exception.getMessage());
      return;
    }
    AuditEvent event =
        newAuditEvent(component, endpoint, method, path, username, status, durationMs, error);
    for (Map.Entry<String, BoundStatement> projection : projectionStatements(event).entrySet()) {
      try {
        executeIdempotently(projection.getValue());
      } catch (RuntimeException exception) {
        try {
          enqueueProjectionRepair(event, projection.getKey(), exception.getMessage());
          log.warn(
              "Audit event {} is missing projection {}; queued for retry: {}",
              event.requestId(),
              projection.getKey(),
              exception.getMessage());
        } catch (RuntimeException queueException) {
          log.error(
              "Audit projection {} failed and recovery record could not be saved for request {}: {}",
              projection.getKey(),
              event.requestId(),
              queueException.getMessage(),
              exception);
        }
      }
    }
  }

  public ProjectionRecoveryResult runProjectionRecoveryExperiment() {
    ensureInitialized();
    AuditEvent event =
        newAuditEvent(
            "ProjectionRecoveryExperiment",
            "/lab/projections/recovery",
            "GET",
            "/lab/projections/recovery/" + UUID.randomUUID(),
            "lab",
            598,
            0,
            "Injected missing endpoint projection");
    Map<String, BoundStatement> projections = projectionStatements(event);
    for (Map.Entry<String, BoundStatement> projection : projections.entrySet()) {
      if (!projection.getKey().equals("endpoint")) executeIdempotently(projection.getValue());
    }
    boolean componentPresent = projectionExists(event, "component");
    boolean endpointBefore = projectionExists(event, "endpoint");
    ProjectionRepair repair =
        enqueueProjectionRepair(event, "endpoint", "Injected partial-write experiment");
    boolean recovered = retryProjection(repair);
    boolean endpointAfter = projectionExists(event, "endpoint");
    return new ProjectionRecoveryResult(
        event.requestId(), componentPresent, !endpointBefore, recovered, endpointAfter);
  }

  public ProjectionRetryResult retryPendingProjections(int hoursBack, int limit) {
    ensureInitialized();
    int hours = normalizeHoursBack(hoursBack);
    int maxRows = Math.max(1, Math.min(limit, 1_000));
    int attempted = 0;
    int recovered = 0;
    int failed = 0;
    Instant anchor = hourBucket(Instant.now());
    for (int offset = 0; offset < hours && attempted < maxRows; offset++) {
      ResultSet rows =
          session.execute(
              selectProjectionRepairs
                  .bind(anchor.minus(offset, ChronoUnit.HOURS), maxRows - attempted)
                  .setConsistencyLevel(ConsistencyLevel.ONE));
      for (Row row : rows) {
        attempted++;
        try {
          if (retryProjection(projectionRepairFrom(row))) recovered++;
          else failed++;
        } catch (RuntimeException exception) {
          failed++;
          log.warn("Projection recovery failed: {}", exception.getMessage());
        }
        if (attempted >= maxRows) break;
      }
    }
    return new ProjectionRetryResult(attempted, recovered, failed);
  }

  @Scheduled(fixedDelayString = "${library.cassandra.repair-interval-ms:30000}")
  public void retryPendingProjectionsInBackground() {
    if (!initialized) return;
    try {
      ProjectionRetryResult result = retryPendingProjections(24, 100);
      if (result.attempted() > 0) {
        log.info(
            "Cassandra audit projection recovery: attempted={}, recovered={}, stillPending={}",
            result.attempted(),
            result.recovered(),
            result.failed());
      }
    } catch (RuntimeException exception) {
      log.warn("Background Cassandra audit projection recovery failed: {}", exception.getMessage());
    }
  }

  public record ConsistencyExperimentResult(
      int operations, String baselineWriteLevel, List<ConsistencyProfileResult> profiles) {}

  public record ConsistencyProfileResult(
      String profile,
      int operations,
      int writeSuccess,
      int readSuccess,
      int successfulPairs,
      int correctReads,
      int staleReads,
      int missingReads,
      int writeUnavailable,
      int readUnavailable,
      int writeTimeouts,
      int readTimeouts,
      int writeOtherErrors,
      int readOtherErrors,
      double availabilityPercent,
      double correctReadPercent,
      double writeAvgMs,
      double readAvgMs,
      double writeP95Ms,
      double readP95Ms,
      double throughputOpsPerSec) {}

  public record ProjectionRecoveryResult(
      UUID requestId,
      boolean componentProjectionWritten,
      boolean endpointMissingBeforeRecovery,
      boolean endpointRecovered,
      boolean endpointPresentAfterRecovery) {}

  public record ProjectionRetryResult(int attempted, int recovered, int failed) {}

  public record LoadExperimentResult(
      String component,
      int threads,
      int requestsPerThread,
      int totalRequests,
      Instant startedAt,
      double avgLatencyMs,
      double p95LatencyMs,
      double throughputOpsPerSec) {}

  public record CompactionInfo(String keyspace, List<TableCompaction> tables) {}

  public record TableCompaction(String table, java.util.Map<String, String> compaction) {}

  private void createSchema() {
    executeSchema(
        "CREATE KEYSPACE IF NOT EXISTS "
            + keyspace
            + " WITH replication = {'class': 'NetworkTopologyStrategy', '"
            + datacenter
            + "': 3}");
    executeSchema(
        "CREATE TABLE IF NOT EXISTS "
            + keyspace
            + ".api_access_by_component_hour ("
            + "component text, bucket_start timestamp, event_time timestamp, request_id uuid, "
            + "username text, method text, path text, endpoint text, status int, duration_ms bigint, error text, "
            + "PRIMARY KEY ((component, bucket_start), event_time, request_id)) "
            + "WITH CLUSTERING ORDER BY (event_time DESC, request_id DESC) "
            + "AND compaction = {'class':'TimeWindowCompactionStrategy','compaction_window_unit':'HOURS','compaction_window_size':'1'}");
    executeSchema(
        "CREATE TABLE IF NOT EXISTS "
            + keyspace
            + ".api_errors_by_component_hour ("
            + "component text, bucket_start timestamp, event_time timestamp, request_id uuid, "
            + "endpoint text, method text, path text, username text, status int, duration_ms bigint, error text, "
            + "PRIMARY KEY ((component, bucket_start), event_time, request_id)) "
            + "WITH CLUSTERING ORDER BY (event_time DESC, request_id DESC) "
            + "AND compaction = {'class':'TimeWindowCompactionStrategy','compaction_window_unit':'HOURS','compaction_window_size':'1'}");
    executeSchema(
        "CREATE TABLE IF NOT EXISTS "
            + keyspace
            + ".api_access_by_endpoint_hour ("
            + "endpoint text, bucket_start timestamp, event_time timestamp, request_id uuid, "
            + "component text, username text, method text, path text, status int, duration_ms bigint, error text, "
            + "PRIMARY KEY ((endpoint, bucket_start), event_time, request_id)) "
            + "WITH CLUSTERING ORDER BY (event_time DESC, request_id DESC) "
            + "AND compaction = {'class':'TimeWindowCompactionStrategy','compaction_window_unit':'HOURS','compaction_window_size':'1'}");
    executeSchema(
        "CREATE TABLE IF NOT EXISTS "
            + keyspace
            + ".api_access_by_status_hour ("
            + "status int, bucket_start timestamp, event_time timestamp, request_id uuid, "
            + "component text, endpoint text, username text, method text, path text, duration_ms bigint, error text, "
            + "PRIMARY KEY ((status, bucket_start), event_time, request_id)) "
            + "WITH CLUSTERING ORDER BY (event_time DESC, request_id DESC) "
            + "AND compaction = {'class':'TimeWindowCompactionStrategy','compaction_window_unit':'HOURS','compaction_window_size':'1'}");
    executeSchema(
        "CREATE TABLE IF NOT EXISTS "
            + keyspace
            + ".consistency_probe (probe_id text PRIMARY KEY, written_at timestamp, payload text)");
    executeSchema(
        "CREATE TABLE IF NOT EXISTS "
            + keyspace
            + ".audit_projection_repair (repair_bucket timestamp, created_at timestamp, request_id uuid, projection text, "
            + "component text, endpoint text, bucket_start timestamp, event_time timestamp, username text, method text, path text, "
            + "status int, duration_ms bigint, error text, attempts int, last_error text, "
            + "PRIMARY KEY ((repair_bucket), created_at, request_id, projection)) "
            + "WITH CLUSTERING ORDER BY (created_at ASC, request_id ASC, projection ASC)");
  }

  private void prepareStatements() {
    insertByComponent =
        session.prepare(
            "INSERT INTO "
                + keyspace
                + ".api_access_by_component_hour "
                + "(component, bucket_start, event_time, request_id, username, method, path, endpoint, status, duration_ms, error) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
    insertByEndpoint =
        session.prepare(
            "INSERT INTO "
                + keyspace
                + ".api_access_by_endpoint_hour "
                + "(endpoint, bucket_start, event_time, request_id, component, username, method, path, status, duration_ms, error) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
    insertByStatus =
        session.prepare(
            "INSERT INTO "
                + keyspace
                + ".api_access_by_status_hour "
                + "(status, bucket_start, event_time, request_id, component, endpoint, username, method, path, duration_ms, error) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
    insertErrorByComponent =
        session.prepare(
            "INSERT INTO "
                + keyspace
                + ".api_errors_by_component_hour "
                + "(component, bucket_start, event_time, request_id, endpoint, method, path, username, status, duration_ms, error) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
    insertProjectionRepair =
        session.prepare(
            "INSERT INTO "
                + keyspace
                + ".audit_projection_repair (repair_bucket, created_at, request_id, projection, component, endpoint, bucket_start, event_time, username, method, path, status, duration_ms, error, attempts, last_error) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
    selectProjectionRepairs =
        session.prepare(
            "SELECT repair_bucket, created_at, request_id, projection, component, endpoint, bucket_start, event_time, username, method, path, status, duration_ms, error, attempts, last_error FROM "
                + keyspace
                + ".audit_projection_repair WHERE repair_bucket = ? LIMIT ?");
    deleteProjectionRepair =
        session.prepare(
            "DELETE FROM "
                + keyspace
                + ".audit_projection_repair WHERE repair_bucket = ? AND created_at = ? AND request_id = ? AND projection = ?");
    updateProjectionRepair =
        session.prepare(
            "UPDATE "
                + keyspace
                + ".audit_projection_repair SET attempts = ?, last_error = ? WHERE repair_bucket = ? AND created_at = ? AND request_id = ? AND projection = ?");
  }

  private AuditEvent newAuditEvent(
      String component,
      String endpoint,
      String method,
      String path,
      String username,
      int status,
      long durationMs,
      String error) {
    Instant eventTime = Instant.now();
    return new AuditEvent(
        component,
        endpoint,
        method,
        path,
        username == null || username.isBlank() ? "anonymous" : username,
        status,
        durationMs,
        normalizeError(error, status),
        eventTime,
        hourBucket(eventTime),
        UUID.randomUUID());
  }

  private Map<String, BoundStatement> projectionStatements(AuditEvent event) {
    Map<String, BoundStatement> statements = new LinkedHashMap<>();
    statements.put(
        "component",
        insertByComponent
            .bind(
                event.component(),
                event.bucketStart(),
                event.eventTime(),
                event.requestId(),
                event.username(),
                event.method(),
                event.path(),
                event.endpoint(),
                event.status(),
                event.durationMs(),
                event.error())
            .setConsistencyLevel(ConsistencyLevel.QUORUM));
    statements.put(
        "endpoint",
        insertByEndpoint
            .bind(
                event.endpoint(),
                event.bucketStart(),
                event.eventTime(),
                event.requestId(),
                event.component(),
                event.username(),
                event.method(),
                event.path(),
                event.status(),
                event.durationMs(),
                event.error())
            .setConsistencyLevel(ConsistencyLevel.QUORUM));
    statements.put(
        "status",
        insertByStatus
            .bind(
                event.status(),
                event.bucketStart(),
                event.eventTime(),
                event.requestId(),
                event.component(),
                event.endpoint(),
                event.username(),
                event.method(),
                event.path(),
                event.durationMs(),
                event.error())
            .setConsistencyLevel(ConsistencyLevel.QUORUM));
    if (event.status() >= 400) {
      statements.put(
          "errors",
          insertErrorByComponent
              .bind(
                  event.component(),
                  event.bucketStart(),
                  event.eventTime(),
                  event.requestId(),
                  event.endpoint(),
                  event.method(),
                  event.path(),
                  event.username(),
                  event.status(),
                  event.durationMs(),
                  event.error())
              .setConsistencyLevel(ConsistencyLevel.QUORUM));
    }
    return statements;
  }

  private void executeIdempotently(BoundStatement statement) {
    RuntimeException last = null;
    for (int attempt = 0; attempt < 2; attempt++) {
      try {
        executeWrite(statement);
        return;
      } catch (RuntimeException exception) {
        last = exception;
      }
    }
    throw last;
  }

  private ProjectionRepair enqueueProjectionRepair(
      AuditEvent event, String projection, RuntimeException failure) {
    return enqueueProjectionRepair(
        event, projection, failure == null ? "unknown failure" : failure.getMessage());
  }

  private ProjectionRepair enqueueProjectionRepair(
      AuditEvent event, String projection, String failureMessage) {
    Instant createdAt = Instant.now();
    Instant repairBucket = hourBucket(createdAt);
    String message = failureMessage == null ? "unknown failure" : failureMessage;
    session.execute(
        insertProjectionRepair
            .bind(
                repairBucket,
                createdAt,
                event.requestId(),
                projection,
                event.component(),
                event.endpoint(),
                event.bucketStart(),
                event.eventTime(),
                event.username(),
                event.method(),
                event.path(),
                event.status(),
                event.durationMs(),
                event.error(),
                0,
                message.length() > 1024 ? message.substring(0, 1024) : message)
            .setConsistencyLevel(ConsistencyLevel.QUORUM));
    return new ProjectionRepair(repairBucket, createdAt, event, projection, 0, message);
  }

  private boolean retryProjection(ProjectionRepair repair) {
    BoundStatement statement = projectionStatements(repair.event()).get(repair.projection());
    if (statement == null)
      throw new IllegalArgumentException("Unknown projection: " + repair.projection());
    try {
      executeIdempotently(statement);
      session.execute(
          deleteProjectionRepair
              .bind(
                  repair.repairBucket(),
                  repair.createdAt(),
                  repair.event().requestId(),
                  repair.projection())
              .setConsistencyLevel(ConsistencyLevel.QUORUM));
      return true;
    } catch (RuntimeException exception) {
      String message = exception.getMessage() == null ? "unknown failure" : exception.getMessage();
      if (message.length() > 1024) message = message.substring(0, 1024);
      try {
        session.execute(
            updateProjectionRepair
                .bind(
                    repair.attempts() + 1,
                    message,
                    repair.repairBucket(),
                    repair.createdAt(),
                    repair.event().requestId(),
                    repair.projection())
                .setConsistencyLevel(ConsistencyLevel.QUORUM));
      } catch (RuntimeException updateException) {
        log.error(
            "Could not update retry metadata for request {}: {}",
            repair.event().requestId(),
            updateException.getMessage());
      }
      log.warn(
          "Projection {} remains pending for request {}: {}",
          repair.projection(),
          repair.event().requestId(),
          exception.getMessage());
      return false;
    }
  }

  private ProjectionRepair projectionRepairFrom(Row row) {
    AuditEvent event =
        new AuditEvent(
            row.getString("component"),
            row.getString("endpoint"),
            row.getString("method"),
            row.getString("path"),
            row.getString("username"),
            row.getInt("status"),
            row.getLong("duration_ms"),
            row.getString("error"),
            row.getInstant("event_time"),
            row.getInstant("bucket_start"),
            row.getUuid("request_id"));
    return new ProjectionRepair(
        row.getInstant("repair_bucket"),
        row.getInstant("created_at"),
        event,
        row.getString("projection"),
        row.getInt("attempts"),
        row.getString("last_error"));
  }

  private boolean projectionExists(AuditEvent event, String projection) {
    String partitionColumn;
    Object partitionValue;
    String table;
    switch (projection) {
      case "component" -> {
        table = "api_access_by_component_hour";
        partitionColumn = "component";
        partitionValue = event.component();
      }
      case "endpoint" -> {
        table = "api_access_by_endpoint_hour";
        partitionColumn = "endpoint";
        partitionValue = event.endpoint();
      }
      case "status" -> {
        table = "api_access_by_status_hour";
        partitionColumn = "status";
        partitionValue = event.status();
      }
      case "errors" -> {
        table = "api_errors_by_component_hour";
        partitionColumn = "component";
        partitionValue = event.component();
      }
      default -> throw new IllegalArgumentException("Unknown projection: " + projection);
    }
    String query =
        "SELECT request_id FROM "
            + keyspace
            + "."
            + table
            + " WHERE "
            + partitionColumn
            + " = ? AND bucket_start = ? AND event_time = ? AND request_id = ?";
    Row row =
        session
            .execute(
                SimpleStatement.builder(query)
                    .addPositionalValues(
                        partitionValue, event.bucketStart(), event.eventTime(), event.requestId())
                    .setConsistencyLevel(ConsistencyLevel.ONE)
                    .build())
            .one();
    return row != null;
  }

  private record AuditEvent(
      String component,
      String endpoint,
      String method,
      String path,
      String username,
      int status,
      long durationMs,
      String error,
      Instant eventTime,
      Instant bucketStart,
      UUID requestId) {}

  private record ProjectionRepair(
      Instant repairBucket,
      Instant createdAt,
      AuditEvent event,
      String projection,
      int attempts,
      String lastError) {}

  private String normalizeError(String error, int status) {
    if (error != null && !error.isBlank()) {
      return error.length() > 1024 ? error.substring(0, 1024) : error;
    }
    if (status >= 400) {
      return "HTTP " + status;
    }
    return null;
  }

  private void executeSchema(String cql) {
    session.execute(SimpleStatement.newInstance(cql).setConsistencyLevel(ConsistencyLevel.ALL));
  }

  private void executeWrite(Statement<?> statement) {
    session.execute(statement);
  }

  private Instant hourBucket(Instant instant) {
    return HourBuckets.start(instant);
  }

  private int normalizeHoursBack(int hoursBack) {
    return Math.max(1, Math.min(hoursBack, MAX_HOURS_BACK));
  }
}
