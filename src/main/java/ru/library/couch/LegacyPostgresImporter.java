package ru.library.couch;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ru.library.model.Event;
import ru.library.model.EventStatus;
import ru.library.model.EventType;
import ru.library.model.Order;
import ru.library.model.OrderStatus;

@Component
public class LegacyPostgresImporter {
  private static final Logger log = LoggerFactory.getLogger(LegacyPostgresImporter.class);
  private final CouchStore couch;
  private final String url;
  private final String username;
  private final String password;

  public LegacyPostgresImporter(
      CouchStore couch,
      @Value("${library.migration.postgres-url:}") String url,
      @Value("${library.migration.postgres-user:library}") String username,
      @Value("${library.migration.postgres-password:library}") String password) {
    this.couch = couch;
    this.url = url;
    this.username = username;
    this.password = password;
  }

  public void importData() {
    if (url.isBlank()) {
      return;
    }
    int importedCount = 0;
    try (Connection connection = DriverManager.getConnection(url, username, password)) {
      connection.setReadOnly(true);
      connection.setAutoCommit(false);
      connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
      try (var statement = connection.createStatement();
          ResultSet rows = statement.executeQuery("SELECT * FROM events ORDER BY id")) {
        while (rows.next()) {
          String id = rows.getString("id");
          if (couch.get("events", id).isPresent()) {
            continue;
          }
          Event event = readEvent(rows);
          ObjectNode document =
              couch.mapper().createObjectNode().put("_id", id).put("kind", "event");
          document.set("data", couch.mapper().valueToTree(event));
          document.set("orders", couch.mapper().valueToTree(readOrders(connection, id)));
          couch.stamp(document, "IMPORT", event.status().name());
          couch.put("events", document);
          importedCount++;
        }
      }
      connection.commit();
    } catch (SQLException exception) {
      throw new IllegalStateException("Cannot import laboratory 1 data from PostgreSQL", exception);
    }
    log.info(
        "Imported {} events from PostgreSQL; existing CouchDB documents were skipped",
        importedCount);
  }

  private Event readEvent(ResultSet row) throws SQLException {
    return new Event(
        row.getString("id"),
        row.getString("title"),
        EventType.valueOf(row.getString("type")),
        row.getTimestamp("date_time").toLocalDateTime(),
        row.getString("hall"),
        row.getInt("total_seats"),
        row.getInt("free_seats"),
        row.getBigDecimal("price"),
        EventStatus.valueOf(row.getString("status")),
        row.getString("description"));
  }

  private List<Order> readOrders(Connection connection, String eventId) throws SQLException {
    List<Order> orders = new ArrayList<>();
    try (var statement =
        connection.prepareStatement(
            "SELECT * FROM orders WHERE event_id=? ORDER BY created_at,id")) {
      statement.setString(1, eventId);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          orders.add(
              new Order(
                  rows.getString("id"),
                  eventId,
                  rows.getString("reader_card"),
                  rows.getString("reader_name"),
                  rows.getInt("seats"),
                  rows.getBigDecimal("total_price"),
                  OrderStatus.valueOf(rows.getString("status")),
                  rows.getString("manager_login"),
                  rows.getTimestamp("created_at").toLocalDateTime()));
        }
      }
    }
    return orders;
  }
}
