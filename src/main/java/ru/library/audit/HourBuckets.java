package ru.library.audit;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

final class HourBuckets {
  private HourBuckets() {}

  static Instant start(Instant instant) {
    return instant.truncatedTo(ChronoUnit.HOURS);
  }
}
