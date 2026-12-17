package ru.library.graph;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.web.bind.annotation.*;
import ru.library.exception.ValidationException;

@RestController
@RequestMapping("/api/graph")
public class GraphController {
  private final GraphService graph;
  public GraphController(GraphService graph) { this.graph = graph; }
  @GetMapping("/reachable/{user}") public JsonNode reachable(@PathVariable String user,
      @RequestParam(defaultValue="FOLLOWS,VIEWED,ATTENDS,PURCHASED") String types,
      @RequestParam(defaultValue="3") int depth) { return graph.reachable(user, types, depth); }
  @GetMapping("/shortest") public JsonNode shortest(@RequestParam String from, @RequestParam String to) { return graph.shortest(from,to); }
  @GetMapping("/explain") public JsonNode explain(@RequestParam String user) { return graph.explain(user); }
  @PostMapping("/experiment") public JsonNode experiment(@RequestParam(defaultValue="100") int reads,
      @RequestParam(defaultValue="100") int updates) {
    if (reads < 0 || reads > 10000 || updates < 0 || updates > 10000)
      throw new ValidationException("reads and updates must be between 0 and 10000");
    return graph.performance(reads,updates);
  }
}
