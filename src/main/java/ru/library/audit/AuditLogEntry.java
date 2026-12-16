package ru.library.audit;

import java.time.Instant;
import java.util.UUID;

public record AuditLogEntry(
    String component,
    String endpoint,
    String method,
    String path,
    String username,
    int status,
    long durationMs,
    String error,
    Instant eventTime,
    UUID requestId) {}
