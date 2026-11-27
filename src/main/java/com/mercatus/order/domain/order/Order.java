package com.mercatus.order.domain.order;

import com.mercatus.order.domain.exception.DomainRuleException;
import com.mercatus.order.domain.order.snapshot.CustomerSnapshot;
import com.mercatus.order.domain.order.snapshot.ShippingAddressSnapshot;
import com.mercatus.order.domain.shared.Money;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

public class Order {

    private final UUID id;
    private final String number;
    private final String idempotencyKey;
    private final OrderCreationRequest creationRequest;
    private final CustomerSnapshot customer;
    private final ShippingAddressSnapshot shippingAddress;
    private final PaymentMethod paymentMethod;
    private final List<OrderItem> items;
    private final Money total;
    private final OrderStatus status;
    private final CancellationReason cancellationReason;
    private final List<OrderTransition> history;
    private final Instant createdAt;
    private final Instant updatedAt;
    private final long version;
    private final String ownerSubject;

    private Order(UUID id, String number, String idempotencyKey, OrderCreationRequest creationRequest,
            CustomerSnapshot customer, ShippingAddressSnapshot shippingAddress, PaymentMethod paymentMethod,
            List<OrderItem> items, Money total, OrderStatus status, CancellationReason cancellationReason,
            List<OrderTransition> history, Instant createdAt, Instant updatedAt, long version, String ownerSubject) {
        Objects.requireNonNull(id);
        Objects.requireNonNull(createdAt);
        Objects.requireNonNull(updatedAt);
        OrderCreationRequest.validateKey(idempotencyKey);

        if (number == null || !number.matches("ORD-[0-9]{12,}")) {
            throw new DomainRuleException("Invalid order number");
        }

        List<OrderItem> copiedItems = List.copyOf(items);
        List<OrderTransition> copiedHistory = List.copyOf(history);

        var identity = new OrderCreationRequest(
                customer.id(), shippingAddress.id(), paymentMethod,
                copiedItems.stream()
                        .map(item -> new OrderCreationRequest.Line(item.skuCode(), item.quantity()))
                        .toList());

        if (!identity.equals(creationRequest)) {
            throw new DomainRuleException("Order must match its creation request");
        }

        var calculated = copiedItems.stream()
                .map(OrderItem::subtotal)
                .reduce(Money.zero(), Money::add);

        if (!calculated.equals(total)) {
            throw new DomainRuleException("Order total must equal item subtotals");
        }

        if (status == null || copiedHistory.isEmpty()) {
            throw new DomainRuleException("Order requires a status and history");
        }

        if (status.carriesCancellationReason() != (cancellationReason != null)) {
            throw new DomainRuleException("Only cancelling or cancelled orders have a cancellation reason");
        }

        this.id = id;
        this.number = number;
        this.idempotencyKey = idempotencyKey;
        this.creationRequest = creationRequest;
        this.customer = customer;
        this.shippingAddress = shippingAddress;
        this.paymentMethod = paymentMethod;
        this.items = copiedItems;
        this.total = total;
        this.status = status;
        this.cancellationReason = cancellationReason;
        this.history = copiedHistory;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
        this.version = version;
        this.ownerSubject = ownerSubject;
    }

    public static Order create(UUID id, String number, String key, OrderCreationRequest request,
            CustomerSnapshot customer, ShippingAddressSnapshot address, List<OrderItem> items, Instant now,
            String ownerSubject) {
        if (ownerSubject == null || ownerSubject.isBlank()) {
            throw new DomainRuleException("Order must have an owner");
        }

        Money total = items.stream()
                .map(OrderItem::subtotal)
                .reduce(Money.zero(), Money::add);

        return new Order(id, number, key, request, customer, address, request.paymentMethod(), items, total,
                OrderStatus.CREATED, null, List.of(OrderTransition.initial(now)), now, now, 0, ownerSubject);
    }

    public static Order reconstitute(UUID id, String number, String key, OrderCreationRequest request,
            CustomerSnapshot customer, ShippingAddressSnapshot address, PaymentMethod paymentMethod,
            List<OrderItem> items, Money total, OrderStatus status, CancellationReason cancellationReason,
            List<OrderTransition> history, Instant createdAt, Instant updatedAt, long version, String ownerSubject) {
        return new Order(id, number, key, request, customer, address, paymentMethod, items, total, status,
                cancellationReason, history, createdAt, updatedAt, version, ownerSubject);
    }

    public Order awaitPayment(Instant now) {
        return moveTo(OrderStatus.AWAITING_PAYMENT, null, TransitionTrigger.INVENTORY_RESERVED, TransitionActor.SAGA,
                now);
    }

    public Order cancel(CancellationReason reason, TransitionTrigger trigger, Instant now) {
        Objects.requireNonNull(reason);

        return moveTo(OrderStatus.CANCELLED, reason, trigger, TransitionActor.SAGA, now);
    }

    public Order requestCancellation(CancellationReason reason, TransitionTrigger trigger, TransitionActor actor,
            Instant now) {
        Objects.requireNonNull(reason);

        return moveTo(OrderStatus.CANCELLING, reason, trigger, actor, now);
    }

    public Order completeCancellation(TransitionTrigger trigger, TransitionActor actor, Instant now) {
        return moveTo(OrderStatus.CANCELLED, cancellationReason, trigger, actor, now);
    }

    public boolean cancellationStarted() {
        return status.carriesCancellationReason();
    }

    private Order moveTo(OrderStatus target, CancellationReason reason, TransitionTrigger trigger,
            TransitionActor actor, Instant now) {
        Objects.requireNonNull(trigger);
        Objects.requireNonNull(actor);
        Objects.requireNonNull(now);

        if (!status.canMoveTo(target)) {
            throw new DomainRuleException("Order cannot move from " + status + " to " + target);
        }

        var nextHistory = new ArrayList<>(history);
        nextHistory.add(new OrderTransition(status, target, trigger, now, actor));

        return new Order(id, number, idempotencyKey, creationRequest, customer, shippingAddress, paymentMethod, items,
                total, target, reason, nextHistory, createdAt, now, version, ownerSubject);
    }

    public UUID id() {
        return id;
    }

    public String number() {
        return number;
    }

    public String idempotencyKey() {
        return idempotencyKey;
    }

    public OrderCreationRequest creationRequest() {
        return creationRequest;
    }

    public CustomerSnapshot customer() {
        return customer;
    }

    public ShippingAddressSnapshot shippingAddress() {
        return shippingAddress;
    }

    public PaymentMethod paymentMethod() {
        return paymentMethod;
    }

    public List<OrderItem> items() {
        return items;
    }

    public Money total() {
        return total;
    }

    public OrderStatus status() {
        return status;
    }

    public CancellationReason cancellationReason() {
        return cancellationReason;
    }

    public List<OrderTransition> history() {
        return history;
    }

    public Instant createdAt() {
        return createdAt;
    }

    public Instant updatedAt() {
        return updatedAt;
    }

    public long version() {
        return version;
    }

    public String ownerSubject() {
        return ownerSubject;
    }
}
