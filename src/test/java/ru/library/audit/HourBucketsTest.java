package ru.library.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class HourBucketsTest {
  @Test
  void truncatesInstantsToTheStartOfTheHourInUtc() {
    assertEquals(
        Instant.parse("2026-11-14T15:00:00Z"),
        HourBuckets.start(Instant.parse("2026-11-14T15:47:32.123Z")));
  }
}
