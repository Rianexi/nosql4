package ru.library.graph;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import ru.library.service.EventService;
import ru.library.model.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties="library.demo-data=false")
class GraphApiTest {
  @Autowired GraphService graph;
  @Autowired EventService events;
  @Autowired TestRestTemplate template;

  @Test void reachableFiltersByEdgeTypes() {
    String suffix=UUID.randomUUID().toString();
    String alice="alice-"+suffix, bob="bob-"+suffix, eventId="event-"+suffix;
    graph.ensureUser(alice); graph.ensureUser(bob);
    graph.projectEvent(eventId, new Event(eventId,"test",EventType.LECTURE,LocalDateTime.now(),"hall",1,1,BigDecimal.ZERO,EventStatus.OPEN,""));
    graph.follow(alice,bob); graph.recordView(alice,eventId);
    var followed=graph.reachable(alice,"FOLLOWS",1);
    var viewed=graph.reachable(alice,"VIEWED",1);
    assertTrue(containsExternalId(followed,bob));
    assertFalse(containsExternalId(followed,eventId));
    assertTrue(containsId(viewed,eventId));
    assertFalse(containsExternalId(viewed,bob));
  }

  @Test void shortestPathReturnsTwoHopRoute() {
    String suffix=UUID.randomUUID().toString();
    String a="a-"+suffix,b="b-"+suffix,c="c-"+suffix;
    graph.follow(a,b); graph.follow(b,c);
    var route=graph.shortest(a,c);
    assertEquals(3,route.size()); // SHORTEST_PATH emits start, intermediate and target vertices.
    assertTrue(route.toString().contains(c));
    assertTrue(route.toString().contains(b));
  }

  @Test void deleteEventRemovesGraphEdges() {
    String suffix=UUID.randomUUID().toString(), user="viewer-"+suffix, id="event-"+suffix;
    var created=events.create(new Event(null,"test-"+suffix,EventType.LECTURE,LocalDateTime.now(),"hall",1,1,BigDecimal.ZERO,EventStatus.OPEN,""));
    id=created.event().id();
    graph.recordView(user,id); graph.attend(user,id);
    events.delete(id);
    assertFalse(graph.vertexExists("events",id).get(0).asBoolean());
    assertFalse(graph.edgeExists("views",graph.viewEdgeKey(user,id)).get(0).asBoolean());
    assertFalse(graph.edgeExists("attends",graph.attendEdgeKey(user,id)).get(0).asBoolean());
  }

  @Test void orderProjectionUsesStableReaderIdentityAndCreatesDocuments() {
    String suffix=UUID.randomUUID().toString(), reader="card-"+suffix, event="event-"+suffix;
    Order first=new Order("order-a-"+suffix,event,reader,"Reader",1,BigDecimal.ONE,OrderStatus.CONFIRMED,"ivanova",LocalDateTime.now());
    Order second=new Order("order-b-"+suffix,event,reader,"Reader",1,BigDecimal.ONE,OrderStatus.CONFIRMED,"ivanova",LocalDateTime.now());
    graph.projectOrder(first.id(),event,first); graph.projectOrder(second.id(),event,second);
    assertNotEquals(graph.userKey(reader),graph.userKey("other-"+suffix));
    assertEquals(1,graph.lookupUser(reader).size());
    assertTrue(graph.vertexExists("orders",first.id()).get(0).asBoolean());
    assertTrue(graph.edgeExists("purchases",first.id()).get(0).asBoolean());
  }

  @Test void explainUsesPersistentIndexAndExperimentMeasuresParallelWork() {
    var explain=graph.explain("any-reader",true);
    assertTrue(explain.toString().contains("IndexNode"));
    assertTrue(explain.toString().contains("persistent"));
    var scanPlan=graph.explain("any-reader",false);
    assertTrue(scanPlan.toString().contains("EnumerateCollectionNode"));
    var result=graph.performance(2,2);
    assertEquals(3,result.path("measuredRuns").asInt());
    assertTrue(result.path("edgesProcessed").asInt()>=6);
    assertTrue(result.path("averageLatencyMs").asDouble()>0);
  }

  @Test void apiRejectsUnboundedExperiments() {
    var response=manager().postForEntity("/api/graph/experiment?reads=10001&updates=1",null,String.class);
    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY,response.getStatusCode());
  }

  private TestRestTemplate manager() { return template.withBasicAuth("ivanova","pass"); }
  private boolean containsId(com.fasterxml.jackson.databind.JsonNode nodes,String id) {
    for (var n:nodes) if (id.equals(n.path("_key").asText())) return true;
    return false;
  }
  private boolean containsExternalId(com.fasterxml.jackson.databind.JsonNode nodes,String id) {
    for (var n:nodes) if (id.equals(n.path("externalId").asText())) return true;
    return false;
  }
}
