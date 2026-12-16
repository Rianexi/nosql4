package ru.library.couch;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.security.Principal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import ru.library.exception.ConflictException;

@Component
public class CouchStore {
  private final ObjectMapper mapper;
  private final RestClient http;

  public CouchStore(
      ObjectMapper mapper,
      @Value("${library.couch.url:http://localhost:5984}") String url,
      @Value("${library.couch.user:admin}") String user,
      @Value("${library.couch.password:admin}") String password) {
    this.mapper = mapper;
    http =
        RestClient.builder()
            .baseUrl(url)
            .defaultHeaders(h -> h.setBasicAuth(user, password))
            .build();
  }

  public ObjectMapper mapper() {
    return mapper;
  }

  public ObjectNode request(String method, String path, Object body) {
    try {
      var request = http.method(HttpMethod.valueOf(method)).uri(path);
      return (body == null ? request : request.contentType(MediaType.APPLICATION_JSON).body(body))
          .retrieve()
          .body(ObjectNode.class);
    } catch (RestClientResponseException exception) {
      if (exception.getStatusCode().value() == 409) {
        throw new ConflictException("CouchDB: конфликт _rev; перечитайте документ");
      }
      throw exception;
    }
  }

  public Optional<ObjectNode> get(String database, String id) {
    try {
      return Optional.ofNullable(request("GET", "/" + database + "/" + id, null));
    } catch (RestClientResponseException exception) {
      if (exception.getStatusCode().value() == 404) {
        return Optional.empty();
      }
      throw exception;
    }
  }

  public void put(String database, ObjectNode doc) {
    request("PUT", "/" + database + "/" + doc.path("_id").asText(), doc);
  }

  public List<ObjectNode> all(String database) {
    List<ObjectNode> result = new ArrayList<>();
    request("GET", "/" + database + "/_all_docs?include_docs=true", null)
        .withArray("rows")
        .forEach(
            r -> {
              if (!r.path("id").asText().startsWith("_")) {
                result.add((ObjectNode) r.get("doc"));
              }
            });
    return result;
  }

  public <T> T value(ObjectNode doc, Class<T> type) {
    return mapper.convertValue(doc.get("data"), type);
  }

  public void stamp(ObjectNode doc, String action, String status) {
    String user =
        Optional.ofNullable(SecurityContextHolder.getContext().getAuthentication())
            .map(Principal::getName)
            .orElse("system");
    doc.put("schemaVersion", 2);
    ObjectNode change =
        mapper
            .createObjectNode()
            .put("user", user)
            .put("at", Instant.now().toString())
            .put("action", action)
            .put("status", status);
    doc.set("lastModified", change.deepCopy());
    doc.withArray("history").add(change);
  }

  public static long version(ObjectNode doc) {
    return Long.parseLong(doc.path("_rev").asText("0-x").split("-")[0]);
  }
}
