package ru.library.web;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ru.library.audit.AuditPage;
import ru.library.audit.CassandraAuditQueryService;

@RestController
@RequestMapping("/api/audit")
@ConditionalOnProperty(prefix = "library.cassandra", name = "enabled", havingValue = "true")
public class AuditController {
  private final CassandraAuditQueryService service;

  public AuditController(CassandraAuditQueryService service) {
    this.service = service;
  }

  @GetMapping("/component")
  public AuditPage byComponent(
      @RequestParam String component,
      @RequestParam(defaultValue = "24") int hoursBack,
      @RequestParam(defaultValue = "50") int pageSize,
      @RequestParam(required = false) String pageToken) {
    return service.readByComponent(component, hoursBack, pageSize, pageToken);
  }

  @GetMapping("/errors")
  public AuditPage latestErrors(
      @RequestParam String component,
      @RequestParam(defaultValue = "24") int hoursBack,
      @RequestParam(defaultValue = "50") int pageSize,
      @RequestParam(required = false) String pageToken) {
    return service.readErrorsByComponent(component, hoursBack, pageSize, pageToken);
  }

  @GetMapping("/endpoint")
  public AuditPage byEndpoint(
      @RequestParam String endpoint,
      @RequestParam(defaultValue = "24") int hoursBack,
      @RequestParam(defaultValue = "50") int pageSize,
      @RequestParam(required = false) String pageToken) {
    return service.readByEndpoint(endpoint, hoursBack, pageSize, pageToken);
  }

  @GetMapping("/status")
  public AuditPage byStatus(
      @RequestParam int status,
      @RequestParam(defaultValue = "24") int hoursBack,
      @RequestParam(defaultValue = "50") int pageSize,
      @RequestParam(required = false) String pageToken) {
    return service.readByStatus(status, hoursBack, pageSize, pageToken);
  }
}
