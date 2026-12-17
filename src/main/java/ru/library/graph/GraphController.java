package ru.library.graph;

import com.fasterxml.jackson.databind.JsonNode;
import java.security.Principal;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import ru.library.exception.ValidationException;
import ru.library.model.Order;
import ru.library.service.EventService;
import ru.library.service.OrderService;

@RestController
@RequestMapping("/api/graph")
public class GraphController {
  private final GraphService graph;
  private final EventService events;
  private final OrderService orders;

  public GraphController(GraphService graph, EventService events, OrderService orders) {
    this.graph = graph;
    this.events = events;
    this.orders = orders;
  }

  @PostMapping("/follows/{user}")
  @org.springframework.web.bind.annotation.ResponseStatus(HttpStatus.NO_CONTENT)
  public void follow(@PathVariable String user, Principal principal) {
    graph.follow(principal.getName(), user);
  }

  @DeleteMapping("/follows/{user}")
  @org.springframework.web.bind.annotation.ResponseStatus(HttpStatus.NO_CONTENT)
  public void unfollow(@PathVariable String user, Principal principal) {
    graph.unfollow(principal.getName(), user);
  }

  @PostMapping("/attends/{eventId}")
  @org.springframework.web.bind.annotation.ResponseStatus(HttpStatus.NO_CONTENT)
  public void attend(@PathVariable String eventId, Principal principal) {
    graph.attend(principal.getName(), eventId);
  }

  @GetMapping("/sync/pending")
  public Object pending() {
    return graph.pendingSync();
  }

  @GetMapping("/status")
  public Map<String, Object> status() {
    return Map.of("ready", graph.isReady(), "pending", graph.pendingSync().size());
  }

  @PostMapping("/sync/repair")
  public Map<String, Integer> repair() {
    graph.repairDeletes();
    int count = 0;
    for (var event : events.list()) {
      graph.projectEvent(event.event().id(), event.event());
      count++;
    }
    for (Order order : orders.all()) {
      graph.projectOrder(order.id(), order.eventId(), order);
      count++;
    }
    return Map.of("projected", count, "pending", graph.pendingSync().size());
  }

  @GetMapping("/reachable/{user}")
  public JsonNode reachable(
      @PathVariable String user,
      @RequestParam(defaultValue = "FOLLOWS,VIEWED,ATTENDS,PURCHASED") String types,
      @RequestParam(defaultValue = "3") int depth) {
    return graph.reachable(user, types, depth);
  }

  @GetMapping("/shortest")
  public JsonNode shortest(@RequestParam String from, @RequestParam String to) {
    return graph.shortest(from, to);
  }

  @GetMapping("/explain")
  public JsonNode explain(@RequestParam String user) {
    return graph.explain(user);
  }

  @GetMapping("/explain/compare")
  public Map<String, JsonNode> explainCompare(@RequestParam String user) {
    return Map.of(
        "withIndex", graph.explain(user, true), "withoutIndex", graph.explain(user, false));
  }

  @GetMapping("/profile")
  public Map<String, JsonNode> profile(@RequestParam String user) {
    return Map.of(
        "withIndex", graph.profile(user, true), "withoutIndex", graph.profile(user, false));
  }

  @PostMapping("/experiment")
  public JsonNode experiment(
      @RequestParam(defaultValue = "100") int reads,
      @RequestParam(defaultValue = "100") int updates,
      @RequestParam(defaultValue = "8") int threads) {
    if (reads < 0 || reads > 1_000_000 || updates < 0 || updates > 1_000_000)
      throw new ValidationException("reads and updates must be between 0 and 1000000");
    if (threads < 1 || threads > 64)
      throw new ValidationException("threads must be between 1 and 64");
    return graph.performance(reads, updates, threads);
  }
}
