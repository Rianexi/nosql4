package ru.library.graph;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** ArangoDB graph projection for library users, events and orders. */
@Service
public class GraphService implements ApplicationRunner {
  private final RestClient http;
  private final ObjectMapper mapper;
  private final Map<String, String> pending = new ConcurrentHashMap<>();
  private static final Logger log = LoggerFactory.getLogger(GraphService.class);
  private volatile boolean schemaReady;
  private static final String DB = "/_db/library_graph";

  public GraphService(ObjectMapper mapper, @Value("${library.arango.url:http://localhost:8529}") String url,
      @Value("${library.arango.user:root}") String user, @Value("${library.arango.password:admin}") String password) {
    this.mapper = mapper;
    this.http = RestClient.builder().baseUrl(url)
        .requestFactory(new SimpleClientHttpRequestFactory())
        .defaultHeaders(h -> h.setBasicAuth(user, password)).build();
  }

  @Override public void run(ApplicationArguments args) {
    initializeSchema();
  }
  private synchronized void initializeSchema() {
    if (schemaReady) return;
    try {
    create("/_api/database", Map.of("name", "library_graph"), null);
    for (String c : new String[]{"users", "events", "orders", "interactions", "follows", "views", "purchases", "attends"}) {
      create(DB + "/_api/collection", Map.of("name", c, "type", c.equals("users") || c.equals("events") || c.equals("orders") || c.equals("interactions") ? 2 : 3), null);
    }
    create(DB + "/_api/gharial", Map.of("name", "social", "edgeDefinitions", new Object[]{
              Map.of("collection", "follows", "from", new String[]{"users"}, "to", new String[]{"users"}),
              Map.of("collection", "views", "from", new String[]{"users"}, "to", new String[]{"events"}),
              Map.of("collection", "purchases", "from", new String[]{"users"}, "to", new String[]{"orders"}),
              Map.of("collection", "attends", "from", new String[]{"users"}, "to", new String[]{"events"})}), null);
    create(DB + "/_api/index?collection=users", Map.of("type", "persistent", "fields", new String[]{"externalId"}, "unique", true), null);
    schemaReady=true;
    log.info("ArangoDB graph schema is ready");
    } catch (RuntimeException e) {
      log.error("ArangoDB graph schema initialization failed; CRUD remains available and graph operations will retry initialization",e);
    }
  }
  public boolean isReady() { return schemaReady; }
  private void create(String uri, Object body, Integer ignored) {
    try { http.post().uri(uri).contentType(MediaType.APPLICATION_JSON).body(jsonBytes(body)).retrieve().toBodilessEntity(); }
    catch (org.springframework.web.client.RestClientResponseException e) { if (e.getStatusCode().value()!=409) throw e; }
  }

  public JsonNode reachable(String user, String types, int depth) {
    validateDepth(depth);
    return query("FOR v, e, p IN 1..@depth OUTBOUND CONCAT('users/', @user) GRAPH 'social' FILTER e.type IN @types RETURN DISTINCT v",
        Map.of("user", userKey(user), "depth", depth, "types", types.split(",")));
  }
  public JsonNode shortest(String from, String to) {
    return query("FOR v, e IN OUTBOUND SHORTEST_PATH CONCAT('users/', @from) TO CONCAT('users/', @to) GRAPH 'social' RETURN {vertex:v, edge:e}", Map.of("from", userKey(from), "to", userKey(to)));
  }
  private void validateDepth(int depth) { if (depth < 1 || depth > 8) throw new ru.library.exception.ValidationException("depth must be between 1 and 8"); }
  public String userKey(String externalId) {
    try {
      byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(externalId.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      return java.util.HexFormat.of().formatHex(digest);
    } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
  }
  public void ensureUser(String externalId) {
    String key = userKey(externalId);
    query("UPSERT {_key:@key} INSERT {_key:@key,externalId:@id} UPDATE {} IN users", Map.of("key",key,"id",externalId));
  }
  public void follow(String follower, String followed) {
    if (follower.equals(followed)) throw new ru.library.exception.ValidationException("Self-follow is not allowed");
    ensureUser(follower); ensureUser(followed);
    String key=userKey(follower)+"_"+userKey(followed);
    try { query("UPSERT {_key:@key} INSERT {_key:@key,_from:CONCAT('users/',@from),_to:CONCAT('users/',@to),type:'FOLLOWS',createdAt:DATE_NOW()} UPDATE {} IN follows",
        Map.of("key",key,"from",userKey(follower),"to",userKey(followed))); pending.remove("follow:"+key); }
    catch(RuntimeException e) { pending.put("follow:"+key,follower+"\n"+followed); log.error("Pending follow projection {}",key,e); throw e; }
  }
  public void unfollow(String follower, String followed) {
    try { query("FOR e IN follows FILTER e._from==CONCAT('users/',@from) AND e._to==CONCAT('users/',@to) REMOVE e IN follows",
        Map.of("from",userKey(follower),"to",userKey(followed))); pending.remove("unfollow:"+userKey(follower)+"_"+userKey(followed)); }
    catch(RuntimeException e) { String key=userKey(follower)+"_"+userKey(followed); pending.put("unfollow:"+key,follower+"\n"+followed); log.error("Pending unfollow projection {}",key,e); throw e; }
  }
  public void recordView(String user, String eventId) {
    String pendingKey="view:"+user+":"+eventId;
    try {
      ensureUser(user);
      String key=userKey(user)+"_"+eventId;
      query("UPSERT {_key:@key} INSERT {_key:@key,_from:CONCAT('users/',@user),_to:CONCAT('events/',@event),type:'VIEWED',viewCount:1,lastViewedAt:DATE_NOW()} UPDATE {viewCount:OLD.viewCount+1,lastViewedAt:DATE_NOW()} IN views",
          Map.of("key",key,"user",userKey(user),"event",eventId));
      pending.remove(pendingKey);
    } catch (RuntimeException e) { pending.put(pendingKey,user+"\n"+eventId); log.error("Pending graph view {}:{}",user,eventId,e); }
  }
  public void attend(String user, String eventId) {
    String pendingKey="attend:"+user+":"+eventId;
    try { ensureUser(user); String key=userKey(user)+"_"+eventId;
      query("UPSERT {_key:@key} INSERT {_key:@key,_from:CONCAT('users/',@user),_to:CONCAT('events/',@event),type:'ATTENDS',createdAt:DATE_NOW()} UPDATE {} IN attends",
        Map.of("key",key,"user",userKey(user),"event",eventId)); pending.remove(pendingKey);
    } catch(RuntimeException e) { pending.put(pendingKey,user+"\n"+eventId); log.error("Pending attend projection {}:{}",user,eventId,e); throw e; }
  }
  public String viewEdgeKey(String user,String eventId) { return userKey(user)+"_"+eventId; }
  public String attendEdgeKey(String user,String eventId) { return userKey(user)+"_"+eventId; }
  public String purchaseEdgeKey(String orderId) { return orderId; }
  public JsonNode lookupUser(String externalId) { return query("FOR u IN users FILTER u.externalId==@id RETURN u",Map.of("id",externalId)); }
  public JsonNode edgeExists(String collection, String key) {
    if (!java.util.Set.of("follows","views","attends","purchases").contains(collection)) throw new IllegalArgumentException("Unsupported edge collection");
    return query("RETURN DOCUMENT(CONCAT(@collection,'/',@key)) != null",Map.of("collection",collection,"key",key));
  }
  public JsonNode vertexExists(String collection, String key) {
    if (!java.util.Set.of("users","events","orders","interactions").contains(collection)) throw new IllegalArgumentException("Unsupported vertex collection");
    return query("RETURN DOCUMENT(CONCAT(@collection,'/',@key)) != null",Map.of("collection",collection,"key",key));
  }
  public void repairDeletes() {
    for (String id : pending.keySet().stream().filter(k -> k.startsWith("delete:event:")).toList()) deleteEvent(id.substring("delete:event:".length()));
    for (String id : pending.keySet().stream().filter(k -> k.startsWith("view:")).toList()) retryPair(id,pending.get(id),true);
    for (String id : pending.keySet().stream().filter(k -> k.startsWith("attend:")).toList()) retryPair(id,pending.get(id),false);
    for (String id : pending.keySet().stream().filter(k -> k.startsWith("follow:") || k.startsWith("unfollow:")).toList()) {
      String[] p=pending.get(id).split("\n",2); if(p.length!=2) continue;
      if(id.startsWith("follow:")) follow(p[0],p[1]); else unfollow(p[0],p[1]);
    }
  }
  private void retryPair(String pendingKey,String pair,boolean view) {
    if(pair==null) return; String[] p=pair.split("\n",2); if(p.length!=2) return;
    if(view) recordView(p[0],p[1]); else attend(p[0],p[1]);
  }
  public void projectEvent(String id, Object event) {
    try { query("UPSERT {_key:@id} INSERT MERGE({_key:@id, externalId:@id}, @doc) UPDATE MERGE(OLD,@doc) IN events RETURN NEW",
        Map.of("id", id, "doc", mapper.valueToTree(event))); pending.remove("event:"+id); }
    catch (RuntimeException e) { pending.put("event:"+id,e.toString()); log.error("Pending graph event projection {}",id,e); }
  }
  public void projectOrder(String orderId, String eventId, Object order) {
    try {
    query("UPSERT {_key:@key} INSERT MERGE({_key:@key},@doc) UPDATE MERGE(OLD,@doc) IN orders RETURN NEW", Map.of("key",orderId,"doc",mapper.valueToTree(order)));
    String userKey = userKey(((ru.library.model.Order) order).readerCard());
    query("UPSERT {_key:@user} INSERT {_key:@user,externalId:@id,displayName:@name} UPDATE {displayName:@name} IN users", Map.of("user",userKey,"id",((ru.library.model.Order) order).readerCard(),"name", ((ru.library.model.Order) order).readerName()));
    query("UPSERT {_key:@key} INSERT {_key:@key,_from:CONCAT('users/',@user),_to:CONCAT('orders/',@key),type:'PURCHASED',createdAt:DATE_NOW()} UPDATE {type:'PURCHASED'} IN purchases",
        Map.of("key",orderId,"user", userKey));
    query("UPSERT {_key:@interaction} INSERT {_key:@interaction,kind:'PURCHASE',userId:@user,orderId:@key,eventId:@event} UPDATE {kind:'PURCHASE'} IN interactions",
        Map.of("interaction", orderId, "user", userKey, "key", orderId, "event", eventId));
    pending.remove("order:"+orderId);
    } catch (RuntimeException e) { pending.put("order:"+orderId,e.toString()); log.error("Pending graph order projection {}",orderId,e); }
  }
  public JsonNode explain(String user) {
    return explain(user, true);
  }
  public JsonNode explain(String user, boolean withIndex) {
    String q = withIndex ? "FOR u IN users FILTER u.externalId == @id RETURN u" : "FOR u IN users FILTER u.displayName == @id RETURN u";
    return http.post().uri(DB + "/_api/explain").contentType(MediaType.APPLICATION_JSON)
        .body(jsonBytes(Map.of("query", q, "bindVars", Map.of("id",user))))
        .retrieve().body(JsonNode.class);
  }
  public JsonNode performance(int reads, int updates) {
    if (reads < 0 || reads > 10000 || updates < 0 || updates > 10000) throw new IllegalArgumentException("reads and updates must be between 0 and 10000");
    int warmup=Math.min(10,Math.max(1,reads));
    String run=java.util.UUID.randomUUID().toString().replace("-","");
    runWorkload("warmup"+run,warmup,Math.min(10,Math.max(1,updates)));
    java.util.List<Map<String,Object>> samples=new java.util.ArrayList<>();
    int vertices=0, edges=0;
    for(int series=0;series<3;series++) {
      Map<String,Object> sample=runWorkload(run+series,reads,updates); samples.add(sample);
      vertices+=(int)sample.get("verticesProcessed"); edges+=(int)sample.get("edgesProcessed");
    }
    double avg=samples.stream().mapToDouble(s->(double)s.get("latencyMs")).average().orElse(0);
    double p95=samples.stream().mapToDouble(s->(double)s.get("latencyMs")).sorted().skip(2).findFirst().orElse(avg);
    return mapper.valueToTree(Map.of("warmupRuns",1,"measuredRuns",3,"readsPerRun",reads,"updatesPerRun",updates,"verticesProcessed",vertices,"edgesProcessed",edges,"averageLatencyMs",avg,"p95LatencyMs",p95,"runs",samples));
  }
  private Map<String,Object> runWorkload(String run,int reads,int updates) {
    String source="bench-source-"+run, sourceKey=userKey(source);
    ensureUser(source);
    for(int i=0;i<updates;i++) ensureUser("bench-target-"+run+"-"+i);
    long start=System.nanoTime();
    CompletableFuture<Integer> readTask=CompletableFuture.supplyAsync(()->{int n=0;for(int i=0;i<reads;i++)n+=reachable(source,"FOLLOWS",1).size();return n;});
    CompletableFuture<Integer> updateTask=CompletableFuture.supplyAsync(()->{int n=0;for(int i=0;i<updates;i++){String target=userKey("bench-target-"+run+"-"+i);String key=sourceKey+"_"+target;
      JsonNode r=query("UPSERT {_key:@key} INSERT {_key:@key,_from:CONCAT('users/',@from),_to:CONCAT('users/',@to),type:'FOLLOWS'} UPDATE {updatedAt:DATE_NOW()} IN follows RETURN NEW",Map.of("key",key,"from",sourceKey,"to",target)); if(!r.isEmpty())n++;}return n;});
    int v=readTask.join(),e=updateTask.join();
    return Map.of("latencyMs",(System.nanoTime()-start)/1_000_000.0,"verticesProcessed",v,"edgesProcessed",e);
  }
  public void deleteEvent(String id) {
    try {
      query("FOR e IN views FILTER e._to==CONCAT('events/',@id) REMOVE e IN views", Map.of("id",id));
      query("FOR e IN attends FILTER e._to==CONCAT('events/',@id) REMOVE e IN attends", Map.of("id",id));
      query("REMOVE @id IN events", Map.of("id",id));
      pending.remove("delete:event:"+id);
    } catch (RuntimeException e) { pending.put("delete:event:"+id,e.toString()); log.error("Pending graph deletion for event {}",id,e); }
  }
  public JsonNode pendingSync() { return mapper.valueToTree(pending); }
  private JsonNode query(String q, Map<String,Object> bind) {
    if (!schemaReady) initializeSchema();
    if (!schemaReady) throw new IllegalStateException("ArangoDB graph schema is unavailable");
    return http.post().uri(DB + "/_api/cursor").contentType(MediaType.APPLICATION_JSON)
        .body(jsonBytes(Map.of("query", q, "bindVars", bind))).retrieve().body(JsonNode.class).path("result");
  }
  private byte[] jsonBytes(Object value) {
    try { return mapper.writeValueAsBytes(value); }
    catch (java.io.IOException e) { throw new IllegalStateException("Cannot encode ArangoDB request", e); }
  }
}
