package ru.library.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "library.demo-data=false")
class GraphApiTest {
  @Autowired TestRestTemplate template;

  @Test void experimentReportsCompletedReadsAndEdgeUpdates() {
    ResponseEntity<String> response = manager().postForEntity(
        "/api/graph/experiment?reads=2&updates=2", null, String.class);
    assertEquals(HttpStatus.OK, response.getStatusCode());
    assertTrue(response.getBody().contains("\"reads\":2"));
    assertTrue(response.getBody().contains("\"updates\":2"));
    assertTrue(response.getBody().contains("\"edgesProcessed\":2"));
    assertTrue(response.getBody().contains("latencyMs"));
  }

  @Test void explainUsesPersistentExternalIdIndex() {
    ResponseEntity<String> response = manager().getForEntity(
        "/api/graph/explain?user=bench-source", String.class);
    assertEquals(HttpStatus.OK, response.getStatusCode());
    assertTrue(response.getBody().contains("IndexNode"));
    assertTrue(response.getBody().contains("persistent"));
    assertTrue(response.getBody().contains("externalId"));
  }

  @Test void rejectsUnboundedExperimentSizes() {
    ResponseEntity<String> response = manager().postForEntity(
        "/api/graph/experiment?reads=10001&updates=1", null, String.class);
    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, response.getStatusCode());
  }

  private TestRestTemplate manager() {
    return template.withBasicAuth("ivanova", "pass");
  }
}
