package ru.library.exception;

public class CassandraUnavailableException extends RuntimeException {
  public CassandraUnavailableException(String message, Throwable cause) {
    super(message, cause);
  }
}
