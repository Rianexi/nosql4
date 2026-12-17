package ru.library.web;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import ru.library.couch.CouchBootstrap;
import ru.library.couch.CouchStore;
import ru.library.kv.KvTemplate;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "library.demo-data=false")
class DocumentApiTest {

  @Value("${TEST_COUCH_REPLICA_URL:http://localhost:5985}")
  String couchReplicaUrl;

  @Autowired private TestRestTemplate rest;
  @Autowired private ObjectMapper mapper;
  @Autowired private CouchStore couch;
  @Autowired private CouchBootstrap bootstrap;
  @Autowired private KvTemplate kv;

  private TestRestTemplate api() {
    return rest.withBasicAuth("ivanova", "pass");
  }

  private ObjectNode createEvent() {
    return api()
        .postForObject(
            "/api/events",
            Map.of(
                "title",
                "Lab 2 test",
                "type",
                "LECTURE",
                "dateTime",
                "2027-01-01T12:00:00",
                "hall",
                "A",
                "totalSeats",
                5,
                "freeSeats",
                5,
                "price",
                10,
                "status",
                "OPEN",
                "description",
                "integration test"),
            ObjectNode.class);
  }

  @Test
  void revisionsQueriesCacheValidationAndReplication() throws Exception {
    ObjectNode created = createEvent();
    ObjectNode event = (ObjectNode) created.get("event");
    String id = event.path("id").asText();
    String documentPath = "/api/documents/events/" + id;
    ObjectNode document = api().getForObject(documentPath, ObjectNode.class);
    HttpHeaders headers = new HttpHeaders();
    headers.set("If-Match", document.path("_rev").asText());
    HttpEntity<ObjectNode> update = new HttpEntity<>(event, headers);
    assertEquals(
        HttpStatus.OK,
        api().exchange(documentPath, HttpMethod.PUT, update, ObjectNode.class).getStatusCode());
    assertEquals(
        HttpStatus.CONFLICT,
        api().exchange(documentPath, HttpMethod.PUT, update, ObjectNode.class).getStatusCode());

    ObjectNode query = mapper.createObjectNode();
    query.set(
        "selector",
        mapper.valueToTree(
            Map.of("data.type", "LECTURE", "lastModified.at", Map.of("$gte", "2020"))));
    query.putArray("sort").addObject().put("data.type", "asc");
    query.withArray("sort").addObject().put("lastModified.at", "asc");
    query.put("limit", 2);
    query.putArray("use_index").add("by-type-date").add("by-type-date");
    ObjectNode plan = api().postForObject("/api/documents/explain", query, ObjectNode.class);
    assertEquals("by-type-date", plan.path("index").path("name").asText());
    Files.createDirectories(Path.of("target"));
    Files.writeString(Path.of("target", "explain.json"), plan.toPrettyString());
    ObjectNode first = api().postForObject("/api/documents/search", query, ObjectNode.class);
    assertEquals(first, api().postForObject("/api/documents/search", query, ObjectNode.class));
    query.put("bookmark", first.path("bookmark").asText());
    assertTrue(api().postForObject("/api/documents/search", query, ObjectNode.class).has("docs"));

    ObjectNode nested = mapper.createObjectNode();
    nested.set(
        "selector",
        mapper.valueToTree(
            Map.of(
                "_id",
                id,
                "history",
                Map.of("$elemMatch", Map.of("user", "ivanova", "action", "UPDATE")))));
    assertEquals(
        1,
        api()
            .postForObject("/api/documents/search", nested, ObjectNode.class)
            .withArray("docs")
            .size());
    ObjectNode byId = mapper.createObjectNode();
    byId.set("selector", mapper.valueToTree(Map.of("_id", id)));
    ObjectNode before = api().postForObject("/api/documents/search", byId, ObjectNode.class);
    event.put("title", "Changed title");
    headers.set("If-Match", before.withArray("docs").get(0).path("_rev").asText());
    assertEquals(
        HttpStatus.OK,
        api()
            .exchange(
                documentPath, HttpMethod.PUT, new HttpEntity<>(event, headers), ObjectNode.class)
            .getStatusCode());
    ObjectNode after = api().postForObject("/api/documents/search", byId, ObjectNode.class);
    assertEquals(
        "Changed title", after.withArray("docs").get(0).path("data").path("title").asText());
    assertTrue(
        kv.store().getPrefix("/library/couch-cache/").stream()
            .allMatch(entry -> entry.leaseId() != 0));

    ObjectNode invalid = api().getForObject(documentPath, ObjectNode.class);
    ((ObjectNode) invalid.get("data")).put("freeSeats", -1);
    assertEquals(
        HttpStatus.FORBIDDEN,
        assertThrows(HttpClientErrorException.class, () -> couch.put("events", invalid))
            .getStatusCode());
    assertFalse(
        api()
            .getForObject("/api/documents/analytics/user-actions", ObjectNode.class)
            .withArray("rows")
            .isEmpty());
    assertEquals(
        Map.of("events", 0, "orders", 0),
        api().postForObject("/api/documents/migrate", null, Map.class));

    TestRestTemplate replica = new TestRestTemplate("admin", "admin");
    String revision = api().getForObject(documentPath, ObjectNode.class).path("_rev").asText();
    boolean replicated = false;
    for (int attempt = 0; attempt < 50; attempt++) {
      JsonNode copy = replica.getForObject(couchReplicaUrl + "/events/" + id, ObjectNode.class);
      if (copy != null && revision.equals(copy.path("_rev").asText())) {
        replicated = true;
        break;
      }
      Thread.sleep(200);
    }
    assertTrue(replicated, "Document was not replicated to the second node");
    api().delete("/api/events/" + id);
    assertEquals(
        HttpStatus.NOT_FOUND,
        api().getForEntity("/api/events/" + id, ObjectNode.class).getStatusCode());
  }

  @Test
  void relatedOrdersAndRepeatedCancellation() {
    String eventId = createEvent().path("event").path("id").asText();
    ObjectNode result =
        api()
            .postForObject(
                "/api/orders",
                Map.of(
                    "eventId", eventId, "readerCard", "test", "readerName", "Reader", "seats", 2),
                ObjectNode.class);
    String orderId = result.path("order").path("id").asText();
    assertEquals(
        1,
        api()
            .getForObject("/api/documents/events/" + eventId + "/related", ObjectNode.class)
            .withArray("docs")
            .size());
    api().postForObject("/api/orders/" + orderId + "/cancel", null, ObjectNode.class);
    api().postForObject("/api/orders/" + orderId + "/cancel", null, ObjectNode.class);
    assertEquals(
        5,
        api()
            .getForObject("/api/events/" + eventId, ObjectNode.class)
            .path("event")
            .path("freeSeats")
            .asInt());
  }

  @Test
  void migrationChangesLegacyDocumentsOnlyOnce() {
    String database = "migration_test_" + UUID.randomUUID().toString().replace("-", "");
    couch.request("PUT", "/" + database, null);
    try {
      ObjectNode legacy = mapper.createObjectNode().put("_id", "legacy").put("kind", "event");
      legacy.set("data", mapper.createObjectNode().put("status", "OPEN"));
      couch.put(database, legacy);
      assertEquals(1, bootstrap.migrate(database));
      String revision = couch.get(database, "legacy").orElseThrow().path("_rev").asText();
      assertEquals(0, bootstrap.migrate(database));
      ObjectNode migrated = couch.get(database, "legacy").orElseThrow();
      assertEquals(revision, migrated.path("_rev").asText());
      assertEquals(2, migrated.path("schemaVersion").asInt());
      assertEquals(1, migrated.withArray("history").size());
    } finally {
      couch.request("DELETE", "/" + database, null);
    }
  }
}
