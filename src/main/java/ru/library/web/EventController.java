package ru.library.web;

import java.security.Principal;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import ru.library.model.Event;
import ru.library.service.EventService;
import ru.library.web.dto.EventView;

@RestController
@RequestMapping("/api/events")
public class EventController {
  private final EventService service;

  public EventController(EventService service) {
    this.service = service;
  }

  @GetMapping
  public List<EventView> list() {
    return service.list();
  }

  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  public EventView create(@RequestBody Event e) {
    return service.create(e);
  }

  @GetMapping("/{id}")
  public EventView open(@PathVariable String id, Principal principal) {
    return service.open(id, principal == null ? null : principal.getName());
  }

  @DeleteMapping("/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void delete(@PathVariable String id) {
    service.delete(id);
  }

  @PutMapping("/{id}")
  public EventView update(
      @PathVariable String id, @RequestHeader("If-Match") long revision, @RequestBody Event e) {
    return service.update(id, e, revision);
  }

  @GetMapping("/{id}/held")
  public Map<String, Integer> held(@PathVariable String id) {
    return Map.of("heldSeats", service.heldSeats(id));
  }
}
