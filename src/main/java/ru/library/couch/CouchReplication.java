package ru.library.couch;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientResponseException;

@Component
public class CouchReplication {
  private final CouchStore couch;
  private final boolean enabled;
  private final String sourceUrl;
  private final String replicaUrl;
  private final String username;
  private final String password;

  public CouchReplication(
      CouchStore couch,
      @Value("${library.couch.replication.enabled:true}") boolean enabled,
      @Value("${library.couch.replication.source:http://couchdb:5984}") String sourceUrl,
      @Value("${library.couch.replication.target:http://couchdb-replica:5984}") String replicaUrl,
      @Value("${library.couch.user:admin}") String username,
      @Value("${library.couch.password:admin}") String password) {
    this.couch = couch;
    this.enabled = enabled;
    this.sourceUrl = sourceUrl;
    this.replicaUrl = replicaUrl;
    this.username = username;
    this.password = password;
  }

  public void configure() {
    if (!enabled) {
      return;
    }
    try {
      couch.request("PUT", "/_replicator", null);
    } catch (RestClientResponseException exception) {
      if (exception.getStatusCode().value() != 412) {
        throw exception;
      }
    }
    for (String database : new String[] {"events", "orders"}) {
      configureJob(database + "-forward", sourceUrl, replicaUrl, database);
      configureJob(database + "-backward", replicaUrl, sourceUrl, database);
    }
  }

  private void configureJob(String id, String source, String target, String database) {
    ObjectNode job =
        couch
            .mapper()
            .valueToTree(
                Map.of(
                    "_id",
                    id,
                    "source",
                    endpoint(source, database),
                    "target",
                    endpoint(target, database),
                    "continuous",
                    true,
                    "create_target",
                    true));
    couch
        .get("_replicator", id)
        .ifPresent(existing -> job.put("_rev", existing.path("_rev").asText()));
    couch.put("_replicator", job);
  }

  private Map<String, Object> endpoint(String baseUrl, String database) {
    return Map.of(
        "url",
        baseUrl + "/" + database,
        "auth",
        Map.of("basic", Map.of("username", username, "password", password)));
  }
}
