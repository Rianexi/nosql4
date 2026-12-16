package ru.library.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Base64;
import java.util.Objects;
import ru.library.exception.ValidationException;

final class AuditPageTokenCodec {
  private final ObjectMapper mapper;

  AuditPageTokenCodec(ObjectMapper mapper) {
    this.mapper = mapper;
  }

  Cursor decode(String token, String queryScope, int hoursBack) {
    if (token == null || token.isBlank()) {
      return new Cursor(0, null, queryScope, hoursBack, 0);
    }
    try {
      byte[] bytes = Base64.getUrlDecoder().decode(token);
      Cursor cursor = mapper.readValue(bytes, Cursor.class);
      if (cursor.bucketOffset() < 0
          || cursor.bucketOffset() >= hoursBack
          || cursor.hoursBack() != hoursBack
          || cursor.anchorBucketEpochSecond() <= 0
          || cursor.anchorBucketEpochSecond() % 3600 != 0
          || !Objects.equals(cursor.queryScope(), queryScope)) {
        throw new ValidationException("pageToken не относится к этому запросу");
      }
      return cursor;
    } catch (ValidationException exception) {
      throw exception;
    } catch (Exception exception) {
      throw new ValidationException("Некорректный pageToken");
    }
  }

  String encode(Cursor cursor) {
    try {
      return Base64.getUrlEncoder()
          .withoutPadding()
          .encodeToString(mapper.writeValueAsBytes(cursor));
    } catch (Exception exception) {
      throw new IllegalStateException("Cannot encode Cassandra page token", exception);
    }
  }

  record Cursor(
      int bucketOffset,
      String pagingState,
      String queryScope,
      int hoursBack,
      long anchorBucketEpochSecond) {}
}
