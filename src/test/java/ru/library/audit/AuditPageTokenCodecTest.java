package ru.library.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import ru.library.exception.ValidationException;

class AuditPageTokenCodecTest {
  private final AuditPageTokenCodec codec = new AuditPageTokenCodec(new ObjectMapper());

  @Test
  void roundTripsCursorAndBindsItToTheOriginalQuery() {
    AuditPageTokenCodec.Cursor expected =
        new AuditPageTokenCodec.Cursor(
            2, "driver-state", "errors:EventController", 24, 1794668400L);

    String token = codec.encode(expected);

    assertEquals(expected, codec.decode(token, "errors:EventController", 24));
    assertThrows(
        ValidationException.class, () -> codec.decode(token, "errors:OrderController", 24));
    assertThrows(
        ValidationException.class, () -> codec.decode(token, "errors:EventController", 12));
  }

  @Test
  void rejectsMalformedAndOutOfRangeTokens() {
    assertThrows(ValidationException.class, () -> codec.decode("not-base64!", "component:C", 24));
    String negativeOffset =
        java.util.Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(
                "{\"bucketOffset\":-1,\"pagingState\":null,\"queryScope\":\"component:C\",\"hoursBack\":24}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    assertThrows(ValidationException.class, () -> codec.decode(negativeOffset, "component:C", 24));
  }

  @Test
  void blankTokenStartsAtTheNewestBucket() {
    AuditPageTokenCodec.Cursor cursor = codec.decode(" ", "component:C", 24);

    assertEquals(0, cursor.bucketOffset());
    assertNull(cursor.pagingState());
  }
}
