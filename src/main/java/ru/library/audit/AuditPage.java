package ru.library.audit;

import java.util.List;

public record AuditPage(List<AuditLogEntry> items, String nextPageToken) {}
