package ru.library.couch;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientResponseException;
import ru.library.repo.OrderRepository;

@Component
public class CouchBootstrap {
  private final CouchStore couch;
  private final OrderRepository orders;
  private final CouchReplication replication;
  private final LegacyPostgresImporter importer;

  public CouchBootstrap(
      CouchStore couch,
      OrderRepository orders,
      CouchReplication replication,
      LegacyPostgresImporter importer) {
    this.couch = couch;
    this.orders = orders;
    this.replication = replication;
    this.importer = importer;
  }

  @EventListener(ApplicationReadyEvent.class)
  @Order(1)
  public void initialize() {
    createDatabase("events");
    createDatabase("orders");
    importer.importData();
    for (String database : List.of("events", "orders")) {
      migrate(database);
      installDesignDocument(database);
    }
    createIndex("events", "by-type-date", List.of("data.type", "lastModified.at"));
    createIndex("orders", "by-event", List.of("data.eventId"));
    orders.repair();
    replication.configure();
  }

  private void createDatabase(String database) {
    try {
      couch.request("PUT", "/" + database, null);
    } catch (RestClientResponseException exception) {
      if (exception.getStatusCode().value() != 412) {
        throw exception;
      }
    }
  }

  private void installDesignDocument(String database) {
    ObjectNode design = couch.mapper().createObjectNode().put("_id", "_design/lab");
    design.put("validate_doc_update", readScript("validate.js"));
    if (database.equals("events")) {
      design.set(
          "views",
          couch
              .mapper()
              .valueToTree(
                  Map.of(
                      "user_actions",
                      Map.of("map", readScript("user-actions.js"), "reduce", "_sum"))));
    }
    couch
        .get(database, "_design/lab")
        .ifPresent(existing -> design.put("_rev", existing.path("_rev").asText()));
    couch.put(database, design);
  }

  private void createIndex(String database, String name, List<String> fields) {
    couch.request(
        "POST",
        "/" + database + "/_index",
        Map.of("index", Map.of("fields", fields), "ddoc", name, "name", name, "type", "json"));
  }

  private String readScript(String filename) {
    try {
      return new ClassPathResource("couchdb/" + filename)
          .getContentAsString(StandardCharsets.UTF_8);
    } catch (IOException exception) {
      throw new IllegalStateException("Cannot read CouchDB script: " + filename, exception);
    }
  }

  public int migrate(String database) {
    int migratedCount = 0;
    for (ObjectNode document : couch.all(database)) {
      if (document.path("schemaVersion").asInt() >= 2) {
        continue;
      }
      couch.stamp(document, "MIGRATE", document.path("data").path("status").asText());
      couch.put(database, document);
      migratedCount++;
    }
    return migratedCount;
  }
}
