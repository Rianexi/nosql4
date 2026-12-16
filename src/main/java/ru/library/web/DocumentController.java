package ru.library.web;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.library.couch.CouchBootstrap;
import ru.library.couch.CouchStore;
import ru.library.exception.ConflictException;
import ru.library.exception.NotFoundException;
import ru.library.exception.ValidationException;
import ru.library.model.Event;
import ru.library.repo.OrderRepository;
import ru.library.service.DocumentQueryService;

@RestController
@RequestMapping("/api/documents")
public class DocumentController {
  private final CouchStore couch;
  private final CouchBootstrap bootstrap;
  private final OrderRepository orders;
  private final DocumentQueryService queries;

  public DocumentController(
      CouchStore couch,
      CouchBootstrap bootstrap,
      OrderRepository orders,
      DocumentQueryService queries) {
    this.couch = couch;
    this.bootstrap = bootstrap;
    this.orders = orders;
    this.queries = queries;
  }

  @GetMapping("/events/{id}")
  public ObjectNode document(@PathVariable String id) {
    return couch
        .get("events", id + "?conflicts=true")
        .orElseThrow(() -> new NotFoundException("Событие не найдено: " + id));
  }

  @GetMapping("/events/{id}/related")
  public ObjectNode related(@PathVariable String id) {
    return couch.request(
        "POST", "/orders/_find", Map.of("selector", Map.of("data.eventId", id), "limit", 1000));
  }

  @PutMapping("/events/{id}")
  public ObjectNode update(
      @PathVariable String id,
      @RequestHeader("If-Match") String revision,
      @RequestBody Event event) {
    ObjectNode document = document(id);
    if (!document.path("_rev").asText().equals(revision.replace("\"", ""))) {
      throw new ConflictException("Устаревшая _rev");
    }
    if (!id.equals(event.id())) {
      throw new ValidationException("id не совпадает");
    }
    document.remove("_conflicts");
    document.set("data", couch.mapper().valueToTree(event));
    couch.stamp(document, "UPDATE", event.status().name());
    couch.put("events", document);
    return document(id);
  }

  @PostMapping("/search")
  public ObjectNode search(@RequestBody ObjectNode query) {
    return queries.search(query);
  }

  @PostMapping("/explain")
  public ObjectNode explain(@RequestBody ObjectNode query) {
    return queries.explain(query);
  }

  @GetMapping("/analytics/user-actions")
  public ObjectNode analytics() {
    return couch.request("GET", "/events/_design/lab/_view/user_actions?group=true", null);
  }

  @PostMapping("/migrate")
  public Map<String, Integer> migrate() {
    return Map.of("events", bootstrap.migrate("events"), "orders", bootstrap.migrate("orders"));
  }

  @PostMapping("/repair-related")
  public Map<String, String> repair() {
    orders.repair();
    return Map.of("status", "ok");
  }
}
