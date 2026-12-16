package ru.library.graph;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.http.client.SimpleClientHttpRequestFactory;

/** ArangoDB graph projection for library users, events and orders. */
@Service
public class GraphService implements ApplicationRunner {
  private final RestClient http;
  private final ObjectMapper mapper;
  private static final String DB = "/_db/library_graph";

  public GraphService(ObjectMapper mapper, @Value("${library.arango.url:http://localhost:8529}") String url,
      @Value("${library.arango.user:root}") String user, @Value("${library.arango.password:admin}") String password) {
    this.mapper = mapper;
    this.http = RestClient.builder().baseUrl(url)
        .requestFactory(new SimpleClientHttpRequestFactory())
        .defaultHeaders(h -> h.setBasicAuth(user, password)).build();
  }

  @Override public void run(ApplicationArguments args) {
    try {
      http.post().uri("/_api/database").contentType(MediaType.APPLICATION_JSON)
          .body(jsonBytes(Map.of("name", "library_graph"))).retrieve().toBodilessEntity();
    } catch (Exception ignored) { }
    for (String c : new String[]{"users", "events", "orders", "interactions", "follows", "views", "purchases", "attends"}) {
      try { http.post().uri(DB + "/_api/collection").contentType(MediaType.APPLICATION_JSON)
          .body(jsonBytes(Map.of("name", c, "type", c.equals("users") || c.equals("events") || c.equals("orders") || c.equals("interactions") ? 2 : 3)))
          .retrieve().toBodilessEntity(); } catch (Exception ignored) { }
    }
    try {
      http.post().uri(DB + "/_api/gharial").contentType(MediaType.APPLICATION_JSON)
          .body(jsonBytes(Map.of("name", "social", "edgeDefinitions", new Object[]{
              Map.of("collection", "follows", "from", new String[]{"users"}, "to", new String[]{"users"}),
              Map.of("collection", "views", "from", new String[]{"users"}, "to", new String[]{"events"}),
              Map.of("collection", "purchases", "from", new String[]{"users"}, "to", new String[]{"orders"}),
              Map.of("collection", "attends", "from", new String[]{"users"}, "to", new String[]{"events"})})))
          .retrieve().toBodilessEntity();
      http.post().uri(DB + "/_api/index?collection=users").contentType(MediaType.APPLICATION_JSON)
          .body(jsonBytes(Map.of("type", "persistent", "fields", new String[]{"externalId"}, "unique", true)))
          .retrieve().toBodilessEntity();
    } catch (Exception ignored) { }
  }

  public JsonNode reachable(String user, String types, int depth) {
    return query("FOR v, e, p IN 1..@depth OUTBOUND CONCAT('users/', @user) GRAPH 'social' FILTER e.type IN @types RETURN DISTINCT v",
        Map.of("user", user, "depth", depth, "types", types.split(",")));
  }
  public JsonNode shortest(String from, String to) {
    return query("FOR v, e IN OUTBOUND SHORTEST_PATH CONCAT('users/', @from) TO CONCAT('users/', @to) GRAPH 'social' RETURN {vertex:v, edge:e}", Map.of("from", from, "to", to));
  }
  public void projectEvent(String id, Object event) {
    try { query("UPSERT {_key:@id} INSERT MERGE({_key:@id, externalId:@id}, @doc) UPDATE MERGE(OLD,@doc) IN events RETURN NEW",
        Map.of("id", id, "doc", mapper.valueToTree(event))); } catch (RuntimeException ignored) { }
  }
  public void projectOrder(String orderId, String eventId, Object order) {
    try {
    query("UPSERT {_key:@key} INSERT MERGE({_key:@key},@doc) UPDATE MERGE(OLD,@doc) IN orders RETURN NEW", Map.of("key",orderId,"doc",mapper.valueToTree(order)));
    String userKey = "reader-" + orderId;
    query("UPSERT {_key:@user} INSERT {_key:@user,externalId:@user,displayName:@name} UPDATE {displayName:@name} IN users", Map.of("user",userKey,"name", "Reader " + orderId));
    query("UPSERT {_key:@key} INSERT {_key:@key,_from:CONCAT('users/',@user),_to:CONCAT('orders/',@key),type:'PURCHASED',createdAt:DATE_NOW()} UPDATE {type:'PURCHASED'} IN purchases",
        Map.of("key",orderId,"user", userKey));
    query("UPSERT {_key:@interaction} INSERT {_key:@interaction,kind:'PURCHASE',userId:@user,orderId:@key,eventId:@event} UPDATE {kind:'PURCHASE'} IN interactions",
        Map.of("interaction", orderId, "user", userKey, "key", orderId, "event", eventId));
    } catch (RuntimeException ignored) { }
  }
  public JsonNode explain(String user) {
    return http.post().uri(DB + "/_api/explain").contentType(MediaType.APPLICATION_JSON)
        .body(jsonBytes(Map.of("query", "FOR u IN users FILTER u.externalId == @id RETURN u", "bindVars", Map.of("id",user))))
        .retrieve().body(JsonNode.class);
  }
  public JsonNode performance(int reads, int updates) {
    if (reads < 0 || reads > 10000 || updates < 0 || updates > 10000) throw new IllegalArgumentException("reads and updates must be between 0 and 10000");
    long start = System.nanoTime();
    String run = java.util.UUID.randomUUID().toString().replace("-", "");
    query("UPSERT {_key:'bench-source'} INSERT {_key:'bench-source',externalId:'bench-source'} UPDATE {} IN users", Map.of());
    CompletableFuture<Integer> readTask = CompletableFuture.supplyAsync(() -> {
      int count=0; for(int i=0;i<reads;i++) count += reachable("bench-source", "FOLLOWS", 2).size(); return count;
    });
    CompletableFuture<Integer> updateTask = CompletableFuture.supplyAsync(() -> {
      int count=0; for(int i=0;i<updates;i++) { String key="bench"+run+i;
        query("UPSERT {_key:@key} INSERT {_key:@key,_from:'users/bench-source',_to:'users/bench-source',type:'FOLLOWS'} UPDATE {updatedAt:DATE_NOW()} IN follows RETURN NEW", Map.of("key", key)); count++; } return count;
    });
    int vertices=readTask.join(), edges=updateTask.join();
    return mapper.valueToTree(Map.of("reads",reads,"updates",updates,"verticesProcessed",vertices,"edgesProcessed",edges,"latencyMs",(System.nanoTime()-start)/1_000_000.0));
  }
  public void deleteEvent(String id) { try { query("FOR c IN ['events','views','attends'] FOR d IN (c=='events' ? (FOR x IN events FILTER x._key==@id RETURN x) : (FOR x IN DOCUMENT(c) FILTER CONTAINS(x._to, CONCAT('/events/',@id)) RETURN x)) REMOVE d IN c", Map.of("id",id)); } catch (RuntimeException ignored) { } }
  private JsonNode query(String q, Map<String,Object> bind) {
    return http.post().uri(DB + "/_api/cursor").contentType(MediaType.APPLICATION_JSON)
        .body(jsonBytes(Map.of("query", q, "bindVars", bind))).retrieve().body(JsonNode.class).path("result");
  }
  private byte[] jsonBytes(Object value) {
    try { return mapper.writeValueAsBytes(value); }
    catch (java.io.IOException e) { throw new IllegalStateException("Cannot encode ArangoDB request", e); }
  }
}
