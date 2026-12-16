package ru.library.audit;

import com.datastax.oss.driver.api.core.ConsistencyLevel;
import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.BoundStatement;
import com.datastax.oss.driver.api.core.cql.PagingState;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.ResultSet;
import com.datastax.oss.driver.api.core.cql.Row;
import com.datastax.oss.driver.api.core.cql.Statement;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import ru.library.config.AppProperties;

@Service
@ConditionalOnProperty(prefix = "library.cassandra", name = "enabled", havingValue = "true")
public class CassandraAuditQueryService {
  private static final int MAX_HOURS_BACK = 24 * 14;

  private final CqlSession session;
  private final AppProperties props;
  private final CassandraAuditService auditService;
  private final AuditPageTokenCodec pageTokenCodec;
  private PreparedStatement selectByComponent;
  private PreparedStatement selectByEndpoint;
  private PreparedStatement selectByStatus;
  private PreparedStatement selectErrorsByComponent;
  private String keyspace;
  private volatile boolean initialized;

  public CassandraAuditQueryService(
      @Lazy CqlSession session,
      ObjectMapper mapper,
      AppProperties props,
      CassandraAuditService auditService) {
    this.session = session;
    this.props = props;
    this.auditService = auditService;
    this.pageTokenCodec = new AuditPageTokenCodec(mapper);
  }

  public AuditPage readByComponent(
      String component, int hoursBack, int pageSize, String pageToken) {
    ensureInitialized();
    return scanBuckets(
        "component:" + component,
        normalizeHoursBack(hoursBack),
        normalizePageSize(pageSize),
        pageToken,
        (bucketStart, pagingState, limit) ->
            executeBucket(
                selectByComponent
                    .bind(component, bucketStart)
                    .setConsistencyLevel(ConsistencyLevel.ONE)
                    .setPageSize(limit),
                pagingState));
  }

  public AuditPage readErrorsByComponent(
      String component, int hoursBack, int pageSize, String pageToken) {
    ensureInitialized();
    return scanBuckets(
        "errors:" + component,
        normalizeHoursBack(hoursBack),
        normalizePageSize(pageSize),
        pageToken,
        (bucketStart, pagingState, limit) ->
            executeBucket(
                selectErrorsByComponent
                    .bind(component, bucketStart)
                    .setConsistencyLevel(ConsistencyLevel.ONE)
                    .setPageSize(limit),
                pagingState));
  }

  public AuditPage readByEndpoint(String endpoint, int hoursBack, int pageSize, String pageToken) {
    ensureInitialized();
    return scanBuckets(
        "endpoint:" + endpoint,
        normalizeHoursBack(hoursBack),
        normalizePageSize(pageSize),
        pageToken,
        (bucketStart, pagingState, limit) ->
            executeBucket(
                selectByEndpoint
                    .bind(endpoint, bucketStart)
                    .setConsistencyLevel(ConsistencyLevel.ONE)
                    .setPageSize(limit),
                pagingState));
  }

  public AuditPage readByStatus(int status, int hoursBack, int pageSize, String pageToken) {
    ensureInitialized();
    return scanBuckets(
        "status:" + status,
        normalizeHoursBack(hoursBack),
        normalizePageSize(pageSize),
        pageToken,
        (bucketStart, pagingState, limit) ->
            executeBucket(
                selectByStatus
                    .bind(status, bucketStart)
                    .setConsistencyLevel(ConsistencyLevel.ONE)
                    .setPageSize(limit),
                pagingState));
  }

  private synchronized void ensureInitialized() {
    if (initialized) return;
    auditService.ensureInitializedForExperiments();
    keyspace = props.cassandra().keyspace();
    selectByComponent = prepareSelect("api_access_by_component_hour", "component");
    selectErrorsByComponent = prepareSelect("api_errors_by_component_hour", "component");
    selectByEndpoint = prepareSelect("api_access_by_endpoint_hour", "endpoint");
    selectByStatus = prepareSelect("api_access_by_status_hour", "status");
    initialized = true;
  }

  private PreparedStatement prepareSelect(String table, String partitionColumn) {
    return session.prepare(
        "SELECT component, endpoint, method, path, username, status, duration_ms, error, event_time, request_id "
            + "FROM "
            + keyspace
            + "."
            + table
            + " WHERE "
            + partitionColumn
            + " = ? AND bucket_start = ?");
  }

  private AuditPage scanBuckets(
      String queryScope, int hoursBack, int pageSize, String pageToken, BucketQuery bucketQuery) {
    AuditPageTokenCodec.Cursor cursor = pageTokenCodec.decode(pageToken, queryScope, hoursBack);
    int offset = cursor.bucketOffset();
    String pagingState = cursor.pagingState();
    Instant anchorBucket =
        cursor.anchorBucketEpochSecond() == 0
            ? HourBuckets.start(Instant.now())
            : Instant.ofEpochSecond(cursor.anchorBucketEpochSecond());
    List<AuditLogEntry> rows = new ArrayList<>(pageSize);
    while (rows.size() < pageSize && offset < hoursBack) {
      Instant bucketStart = anchorBucket.minus(offset, ChronoUnit.HOURS);
      BucketChunk chunk = bucketQuery.fetch(bucketStart, pagingState, pageSize - rows.size());
      rows.addAll(chunk.rows());
      if (rows.size() >= pageSize) {
        if (chunk.nextPagingState() != null) {
          return new AuditPage(
              rows,
              pageTokenCodec.encode(
                  new AuditPageTokenCodec.Cursor(
                      offset,
                      chunk.nextPagingState(),
                      queryScope,
                      hoursBack,
                      anchorBucket.getEpochSecond())));
        }
        if (offset + 1 < hoursBack) {
          return new AuditPage(
              rows,
              pageTokenCodec.encode(
                  new AuditPageTokenCodec.Cursor(
                      offset + 1, null, queryScope, hoursBack, anchorBucket.getEpochSecond())));
        }
        return new AuditPage(rows, null);
      }
      if (chunk.nextPagingState() != null) {
        pagingState = chunk.nextPagingState();
      } else {
        offset++;
        pagingState = null;
      }
    }
    return new AuditPage(rows, null);
  }

  private BucketChunk executeBucket(BoundStatement statement, String pagingState) {
    Statement<?> executable = statement;
    if (pagingState != null && !pagingState.isBlank()) {
      executable = statement.setPagingState(PagingState.fromString(pagingState));
    }
    ResultSet result = session.execute(executable);
    List<AuditLogEntry> rows = new ArrayList<>();
    int rowsOnCurrentPage = result.getAvailableWithoutFetching();
    Iterator<Row> iterator = result.iterator();
    for (int i = 0; i < rowsOnCurrentPage && iterator.hasNext(); i++) {
      rows.add(mapRow(iterator.next()));
    }
    String next =
        result.getExecutionInfo().getSafePagingState() == null
            ? null
            : result.getExecutionInfo().getSafePagingState().toString();
    return new BucketChunk(rows, next);
  }

  private AuditLogEntry mapRow(Row row) {
    return new AuditLogEntry(
        row.getString("component"),
        row.getString("endpoint"),
        row.getString("method"),
        row.getString("path"),
        row.getString("username"),
        row.getInt("status"),
        row.getLong("duration_ms"),
        row.getString("error"),
        row.getInstant("event_time"),
        row.getUuid("request_id"));
  }

  private int normalizePageSize(int requested) {
    int configuredDefault = Math.max(1, props.cassandra().defaultPageSize());
    int configuredMax = Math.max(configuredDefault, props.cassandra().maxPageSize());
    return requested <= 0 ? configuredDefault : Math.min(requested, configuredMax);
  }

  private int normalizeHoursBack(int hoursBack) {
    return Math.max(1, Math.min(hoursBack, MAX_HOURS_BACK));
  }

  @FunctionalInterface
  private interface BucketQuery {
    BucketChunk fetch(Instant bucketStart, String pagingState, int limit);
  }

  private record BucketChunk(List<AuditLogEntry> rows, String nextPagingState) {}
}
