package ru.library.repo;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Repository;
import ru.library.couch.CouchStore;
import ru.library.exception.ConflictException;
import ru.library.exception.NotFoundException;
import ru.library.exception.ValidationException;
import ru.library.model.Event;
import ru.library.model.EventStatus;
import ru.library.model.Order;
import ru.library.model.OrderStatus;
import ru.library.web.dto.OrderRequest;
import ru.library.web.dto.PlaceOrderResult;
import ru.library.graph.GraphService;

@Repository
public class OrderRepository {
  private static final Logger log = LoggerFactory.getLogger(OrderRepository.class);
  private static final int MAX_CONFLICT_RETRIES = 100;
  private final CouchStore couch;
  private final GraphService graph;

  public OrderRepository(CouchStore couch, GraphService graph) {
    this.couch = couch;
    this.graph = graph;
  }

  public List<Order> findAll() {
    List<Order> orders = new ArrayList<>();
    couch
        .all("events")
        .forEach(
            document ->
                document
                    .withArray("orders")
                    .forEach(order -> orders.add(couch.mapper().convertValue(order, Order.class))));
    return orders.stream().sorted(Comparator.comparing(Order::createdAt).reversed()).toList();
  }

  public Optional<Order> find(String id) {
    return findAll().stream().filter(order -> order.id().equals(id)).findFirst();
  }

  public List<Order> findByEvent(String id) {
    return findAll().stream().filter(order -> order.eventId().equals(id)).toList();
  }

  public void project(Order order) {
    ObjectNode document =
        couch
            .get("orders", order.id())
            .orElseGet(
                () ->
                    couch.mapper().createObjectNode().put("_id", order.id()).put("kind", "order"));
    if (document.has("data") && couch.value(document, Order.class).equals(order)) {
      return;
    }
    document.set("data", couch.mapper().valueToTree(order));
    couch.stamp(document, "PROJECT", order.status().name());
    couch.put("orders", document);
  }

  public void repair() {
    findAll().forEach(this::project);
  }

  public PlaceOrderResult place(OrderRequest request, String manager) {
    if (request.seats() <= 0) {
      throw new ValidationException("Количество мест должно быть > 0");
    }
    for (int attempt = 0; attempt < MAX_CONFLICT_RETRIES; attempt++) {
      ObjectNode document =
          couch
              .get("events", request.eventId())
              .orElseThrow(() -> new NotFoundException("Событие не найдено"));
      Event event = couch.value(document, Event.class);
      if (event.status() != EventStatus.OPEN || event.freeSeats() < request.seats()) {
        throw new ValidationException("Регистрация закрыта или недостаточно мест");
      }
      Event updated = event.withFreeSeats(event.freeSeats() - request.seats());
      Order order =
          new Order(
              UUID.randomUUID().toString(),
              event.id(),
              request.readerCard(),
              request.readerName(),
              request.seats(),
              event.price().multiply(BigDecimal.valueOf(request.seats())),
              OrderStatus.CONFIRMED,
              manager,
              LocalDateTime.now());
      document.set("data", couch.mapper().valueToTree(updated));
      document.withArray("orders").add(couch.mapper().valueToTree(order));
      couch.stamp(document, "ORDER_CREATE", event.status().name());
      try {
        couch.put("events", document);
      } catch (ConflictException exception) {
        continue;
      }
      try {
        project(order);
        graph.projectOrder(order.id(), event.id(), order);
      } catch (RuntimeException exception) {
        log.warn("Projection pending: {}", order.id(), exception);
      }
      return new PlaceOrderResult(order, updated);
    }
    throw new ConflictException("Слишком много параллельных изменений");
  }

  public Order cancel(String id) {
    Order initial = find(id).orElseThrow(() -> new NotFoundException("Заказ не найден"));
    for (int attempt = 0; attempt < MAX_CONFLICT_RETRIES; attempt++) {
      ObjectNode document = couch.get("events", initial.eventId()).orElseThrow();
      var array = document.withArray("orders");
      for (int i = 0; i < array.size(); i++) {
        Order order = couch.mapper().convertValue(array.get(i), Order.class);
        if (!order.id().equals(id)) {
          continue;
        }
        if (order.status() == OrderStatus.CANCELLED) {
          return order;
        }
        Order cancelled = order.withStatus(OrderStatus.CANCELLED);
        array.set(i, couch.mapper().valueToTree(cancelled));
        Event event = couch.value(document, Event.class);
        document.set(
            "data",
            couch.mapper().valueToTree(event.withFreeSeats(event.freeSeats() + order.seats())));
        couch.stamp(document, "ORDER_CANCEL", event.status().name());
        try {
          couch.put("events", document);
        } catch (ConflictException exception) {
          break;
        }
        try {
          project(cancelled);
          graph.projectOrder(cancelled.id(), event.id(), cancelled);
        } catch (RuntimeException exception) {
          log.warn("Projection pending: {}", id, exception);
        }
        return cancelled;
      }
    }
    throw new ConflictException("Слишком много параллельных изменений");
  }
}
