package ru.library.repo;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Repository;
import ru.library.couch.CouchStore;
import ru.library.exception.ConflictException;
import ru.library.kv.Versioned;
import ru.library.model.Event;

@Repository
public class EventRepository {
  private final CouchStore couch;

  public EventRepository(CouchStore couch) {
    this.couch = couch;
  }

  private Versioned<Event> wrap(ObjectNode document) {
    long v = CouchStore.version(document);
    return new Versioned<>(couch.value(document, Event.class), v, v, 0);
  }

  public void save(Event event) {
    ObjectNode document =
        couch.mapper().createObjectNode().put("_id", event.id()).put("kind", "event");
    document.set("data", couch.mapper().valueToTree(event));
    couch.stamp(document, "CREATE", event.status().name());
    couch.put("events", document);
  }

  public Optional<Versioned<Event>> find(String id) {
    return couch.get("events", id).map(this::wrap);
  }

  public Optional<Versioned<Event>> findForUpdate(String id) {
    return find(id);
  }

  public List<Versioned<Event>> findAll() {
    return couch.all("events").stream()
        .map(this::wrap)
        .sorted(Comparator.comparing(v -> v.value().dateTime()))
        .toList();
  }

  public boolean updateIfUnchanged(Event event, long expected) {
    ObjectNode document = couch.get("events", event.id()).orElseThrow();
    if (CouchStore.version(document) != expected) {
      return false;
    }
    document.set("data", couch.mapper().valueToTree(event));
    couch.stamp(document, "UPDATE", event.status().name());
    try {
      couch.put("events", document);
      return true;
    } catch (ConflictException exception) {
      return false;
    }
  }

  public void delete(String id) {
    couch
        .get("events", id)
        .ifPresent(
            document -> {
              if (document.withArray("orders").size() > 0) {
                throw new ConflictException("Нельзя удалить событие с заказами");
              }
              document.put("_deleted", true);
              couch.put("events", document);
            });
  }
}
