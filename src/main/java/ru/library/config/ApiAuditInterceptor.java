package ru.library.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import ru.library.audit.CassandraAuditService;

@Component
@ConditionalOnProperty(prefix = "library.cassandra", name = "enabled", havingValue = "true")
public class ApiAuditInterceptor implements HandlerInterceptor {
  private static final String START_ATTR = "api.audit.start.nano";
  private final CassandraAuditService audit;

  public ApiAuditInterceptor(CassandraAuditService audit) {
    this.audit = audit;
  }

  @Override
  public boolean preHandle(
      HttpServletRequest request, HttpServletResponse response, Object handler) {
    request.setAttribute(START_ATTR, System.nanoTime());
    return true;
  }

  @Override
  public void afterCompletion(
      HttpServletRequest request,
      HttpServletResponse response,
      Object handler,
      @Nullable Exception ex) {
    String uri = request.getRequestURI();
    if (!uri.startsWith("/api/")) {
      return;
    }
    long durationMs = 0;
    Object started = request.getAttribute(START_ATTR);
    if (started instanceof Long value) {
      durationMs = (System.nanoTime() - value) / 1_000_000L;
    }
    String component =
        handler instanceof HandlerMethod method ? method.getBeanType().getSimpleName() : "Unknown";
    String endpoint =
        String.valueOf(
            request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE) == null
                ? request.getRequestURI()
                : request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE));
    String error = ex == null ? null : ex.getClass().getSimpleName() + ": " + ex.getMessage();
    String username =
        request.getUserPrincipal() == null ? "anonymous" : request.getUserPrincipal().getName();
    audit.logRequest(
        component,
        endpoint,
        request.getMethod(),
        request.getRequestURI(),
        username,
        response.getStatus(),
        durationMs,
        error);
  }
}
