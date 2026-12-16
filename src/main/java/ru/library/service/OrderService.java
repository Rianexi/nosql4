package ru.library.service;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Service;
import ru.library.exception.ConflictException;
import ru.library.model.Order;
import ru.library.repo.OrderRepository;
import ru.library.web.dto.OrderRequest;
import ru.library.web.dto.PlaceOrderResult;

@Service
public class OrderService {
  private final OrderRepository orders;
  private final AtomicLong conflicts = new AtomicLong();

  public OrderService(OrderRepository orders) {
    this.orders = orders;
  }

  public PlaceOrderResult placeOrder(OrderRequest req, String manager) {
    try {
      return orders.place(req, manager);
    } catch (ConflictException e) {
      conflicts.incrementAndGet();
      throw e;
    }
  }

  public Order cancel(String id) {
    return orders.cancel(id);
  }

  public Optional<Order> find(String id) {
    return orders.find(id);
  }

  public List<Order> all() {
    return orders.findAll();
  }

  public List<Order> byEvent(String id) {
    return orders.findByEvent(id);
  }

  public long conflicts() {
    return conflicts.get();
  }

  public void resetConflicts() {
    conflicts.set(0);
  }
}
