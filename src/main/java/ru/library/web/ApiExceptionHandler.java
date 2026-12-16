package ru.library.web;

import com.datastax.oss.driver.api.core.DriverException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import ru.library.exception.CassandraUnavailableException;
import ru.library.exception.ConflictException;
import ru.library.exception.NotFoundException;
import ru.library.exception.ValidationException;
import ru.library.kv.KvException;

@RestControllerAdvice
public class ApiExceptionHandler {
  public record Err(String error, String message) {}

  @ExceptionHandler(NotFoundException.class)
  @ResponseStatus(HttpStatus.NOT_FOUND)
  public Err notFound(RuntimeException e) {
    return new Err("not_found", e.getMessage());
  }

  @ExceptionHandler(ValidationException.class)
  @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
  public Err validation(RuntimeException e) {
    return new Err("validation", e.getMessage());
  }

  @ExceptionHandler(ConflictException.class)
  @ResponseStatus(HttpStatus.CONFLICT)
  public Err conflict(RuntimeException e) {
    return new Err("conflict", e.getMessage());
  }

  @ExceptionHandler(KvException.class)
  @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
  public Err storage(RuntimeException e) {
    return new Err("storage_error", e.getMessage());
  }

  @ExceptionHandler(CassandraUnavailableException.class)
  @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
  public Err cassandraUnavailable(CassandraUnavailableException e) {
    return new Err("cassandra_unavailable", e.getMessage());
  }

  @ExceptionHandler(DriverException.class)
  @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
  public Err cassandraDriverFailure(DriverException e) {
    return new Err("cassandra_unavailable", "Cassandra временно недоступна");
  }

  @ExceptionHandler(org.springframework.web.client.RestClientResponseException.class)
  public org.springframework.http.ResponseEntity<Err> couch(
      org.springframework.web.client.RestClientResponseException e) {
    int code = e.getStatusCode().value();
    return org.springframework.http.ResponseEntity.status(code == 403 || code == 400 ? 422 : 503)
        .body(new Err("couchdb_error", e.getResponseBodyAsString()));
  }

  @ExceptionHandler(org.springframework.web.client.ResourceAccessException.class)
  @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
  public Err unavailable(RuntimeException e) {
    return new Err("couchdb_unavailable", e.getMessage());
  }
}
