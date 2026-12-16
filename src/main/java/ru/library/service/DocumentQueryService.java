package ru.library.service;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.springframework.stereotype.Service;
import ru.library.couch.CouchStore;
import ru.library.exception.ValidationException;
import ru.library.kv.KvTemplate;

@Service
public class DocumentQueryService {
  private static final int DEFAULT_PAGE_SIZE = 25;
  private static final int MAX_PAGE_SIZE = 1000;
  private static final long CACHE_TTL_SECONDS = 30;
  private final CouchStore couch;
  private final KvTemplate kv;

  public DocumentQueryService(CouchStore couch, KvTemplate kv) {
    this.couch = couch;
    this.kv = kv;
  }

  public ObjectNode search(ObjectNode query) {
    validateQuery(query);
    String sequence = couch.request("GET", "/events", null).path("update_seq").asText();
    String cacheKey = cacheKey(sequence, query);
    var cached = kv.get(cacheKey, ObjectNode.class);
    if (cached.isPresent()) {
      return cached.get().value();
    }
    ObjectNode result = couch.request("POST", "/events/_find", query);
    long lease = kv.store().leaseGrant(CACHE_TTL_SECONDS);
    kv.store().put(cacheKey, kv.toJson(result), lease);
    return result;
  }

  public ObjectNode explain(ObjectNode query) {
    validateQuery(query);
    return couch.request("POST", "/events/_explain", query);
  }

  private void validateQuery(ObjectNode query) {
    int limit = query.path("limit").asInt(DEFAULT_PAGE_SIZE);
    if (!query.path("selector").isObject() || limit < 1 || limit > MAX_PAGE_SIZE) {
      throw new ValidationException("selector должен быть объектом; limit: 1..1000");
    }
    if (!query.has("limit")) {
      query.put("limit", DEFAULT_PAGE_SIZE);
    }
  }

  private String cacheKey(String sequence, ObjectNode query) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256")
              .digest((sequence + query).getBytes(StandardCharsets.UTF_8));
      return "/library/couch-cache/" + HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 is required by the Java runtime", exception);
    }
  }
}
