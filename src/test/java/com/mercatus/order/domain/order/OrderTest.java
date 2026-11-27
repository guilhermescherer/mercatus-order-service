package com.mercatus.order.domain.order;

import com.mercatus.order.domain.exception.DomainRuleException;
import com.mercatus.order.domain.order.snapshot.SkuSnapshot;
import com.mercatus.order.domain.shared.Money;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static com.mercatus.order.support.OrderFixture.*;
import static org.assertj.core.api.Assertions.*;

class OrderTest {

    @Test
    void createsImmutablePurchaseWithExactTotalAndInitialHistory() {
        var order = order();

        assertThat(order.total().amount()).isEqualByComparingTo("115.00");
        assertThat(order.items().getFirst().subtotal().amount()).isEqualByComparingTo("85.00");
        assertThat(order.status()).isEqualTo(OrderStatus.CREATED);
        assertThat(order.cancellationReason()).isNull();
        assertThat(order.createdAt()).isEqualTo(NOW);
        assertThat(order.updatedAt()).isEqualTo(NOW);
        assertThat(order.version()).isZero();
        assertThat(order.history()).containsExactly(new OrderTransition(null, OrderStatus.CREATED,
                TransitionTrigger.ORDER_CREATED, NOW, TransitionActor.HTTP_REQUEST));
        assertThatThrownBy(() -> order.items().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> order.history().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void snapshotsAndCollectionsAreDefensivelyCopied() {
        var attributes = new HashMap<>(Map.of("color", "blue"));
        var sku = new SkuSnapshot("A", "Original", attributes, Money.zero());
        var item = OrderItem.create(sku, 2);
        var items = new ArrayList<>(List.of(item, item("B", "0.00", 3)));
        var order = Order.create(UUID.randomUUID(), "ORD-000000000001", "key", request(), customer(), address(), items, NOW, OWNER);
        attributes.put("color", "red");
        items.clear();

        assertThat(order.items()).hasSize(2);
        assertThat(order.items().getFirst().variationAttributes()).containsEntry("color", "blue");
        assertThat(order.total()).isEqualTo(Money.zero());
        assertThatThrownBy(() -> item.variationAttributes().put("size", "L"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void rejectsEmptyOrderAndDuplicateSkuBeforeCanonicalization() {
        assertThatThrownBy(() -> new OrderCreationRequest(CUSTOMER, ADDRESS, PaymentMethod.PIX, List.of()))
                .isInstanceOf(DomainRuleException.class);
        assertThatThrownBy(() -> new OrderCreationRequest(CUSTOMER, ADDRESS, PaymentMethod.PIX,
                List.of(new OrderCreationRequest.Line("A", 1), new OrderCreationRequest.Line("A", 2))))
                .isInstanceOf(DomainRuleException.class);
        assertThatThrownBy(() -> Order.create(UUID.randomUUID(), "ORD-000000000001", "key", request(),
                customer(), address(), List.of(), NOW, OWNER)).isInstanceOf(DomainRuleException.class);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1, Long.MIN_VALUE})
    void rejectsNonPositiveQuantity(long quantity) {
        assertThatThrownBy(() -> new OrderCreationRequest.Line("A", quantity)).isInstanceOf(DomainRuleException.class);
        assertThatThrownBy(() -> item("A", "1.00", quantity)).isInstanceOf(DomainRuleException.class);
    }

    @Test
    void canonicalIdentityIgnoresItemOrderAndIncludesEveryPurchaseField() {
        var original = request();
        var reversed = new ArrayList<>(original.items());
        java.util.Collections.reverse(reversed);

        assertThat(new OrderCreationRequest(CUSTOMER, ADDRESS, PaymentMethod.PIX, reversed)).isEqualTo(original);
        reversed.clear();

        assertThat(original.items()).hasSize(2);
        assertThat(new OrderCreationRequest(UUID.randomUUID(), ADDRESS, PaymentMethod.PIX, original.items()))
                .isNotEqualTo(original);
        assertThat(new OrderCreationRequest(CUSTOMER, UUID.randomUUID(), PaymentMethod.PIX, original.items()))
                .isNotEqualTo(original);
        assertThat(new OrderCreationRequest(CUSTOMER, ADDRESS, PaymentMethod.CARD, original.items()))
                .isNotEqualTo(original);
        assertThat(new OrderCreationRequest(CUSTOMER, ADDRESS, PaymentMethod.PIX,
                List.of(new OrderCreationRequest.Line("A", 3), new OrderCreationRequest.Line("B", 3))))
                        .isNotEqualTo(original);
        assertThat(new OrderCreationRequest(CUSTOMER, ADDRESS, PaymentMethod.PIX,
                List.of(new OrderCreationRequest.Line("a", 2), new OrderCreationRequest.Line("B", 3))))
                        .isNotEqualTo(original);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", " key", "key ", "\tkey", "key\n"})
    void rejectsInvalidIdempotencyKeys(String key) {
        assertThatThrownBy(() -> OrderCreationRequest.validateKey(key)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void enforcesKeyLengthAndDoesNotNormalizeValidKeys() {
        assertThatCode(() -> OrderCreationRequest.validateKey("a".repeat(128))).doesNotThrowAnyException();
        assertThatCode(() -> OrderCreationRequest.validateKey("A key" )).doesNotThrowAnyException();
        assertThatThrownBy(() -> OrderCreationRequest.validateKey("a".repeat(129)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OrderCreationRequest.validateKey(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsSnapshotsThatDoNotMatchCreationIdentity() {
        assertThatThrownBy(() -> Order.create(UUID.randomUUID(), "ORD-000000000001", "key", request(), customer(),
                address(), List.of(item("A", "42.50", 1), item("B", "10.00", 3)), NOW, OWNER))
                .isInstanceOf(DomainRuleException.class);
    }

    @Test
    void rejectsInconsistentSubtotal() {
        assertThatThrownBy(() -> new OrderItem("A", "Product", Map.of(), 2,
                new Money(new BigDecimal("42.50"), "BRL"), Money.zero())).isInstanceOf(DomainRuleException.class);
    }

    @Test
    void reservedOrderAwaitsPaymentAndRecordsTheTransition() {
        var later = NOW.plusSeconds(5);
        var moved = order().awaitPayment(later);

        assertThat(moved.status()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
        assertThat(moved.cancellationReason()).isNull();
        assertThat(moved.updatedAt()).isEqualTo(later);
        assertThat(moved.history()).hasSize(2);
        assertThat(moved.history().getLast())
                .isEqualTo(new OrderTransition(OrderStatus.CREATED, OrderStatus.AWAITING_PAYMENT,
                        TransitionTrigger.INVENTORY_RESERVED, later, TransitionActor.SAGA));
    }

    @Test
    void outOfStockOrderIsCancelledWithReason() {
        var cancelled = order().cancel(CancellationReason.OUT_OF_STOCK, TransitionTrigger.INVENTORY_RESERVATION_FAILED,
                NOW.plusSeconds(5));

        assertThat(cancelled.status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(cancelled.cancellationReason()).isEqualTo(CancellationReason.OUT_OF_STOCK);
        assertThat(cancelled.history().getLast().trigger()).isEqualTo(TransitionTrigger.INVENTORY_RESERVATION_FAILED);
    }

    @Test
    void decidedOrderRejectsFurtherReservationTransitions() {
        var awaiting = order().awaitPayment(NOW.plusSeconds(1));
        var cancelled = order().cancel(CancellationReason.OUT_OF_STOCK, TransitionTrigger.INVENTORY_RESERVATION_FAILED,
                NOW.plusSeconds(1));

        assertThatThrownBy(() -> awaiting.awaitPayment(NOW.plusSeconds(2))).isInstanceOf(DomainRuleException.class);
        assertThatThrownBy(() -> awaiting.cancel(CancellationReason.OUT_OF_STOCK, TransitionTrigger.INVENTORY_RESERVATION_FAILED, NOW.plusSeconds(2)))
                .isInstanceOf(DomainRuleException.class);
        assertThatThrownBy(() -> cancelled.awaitPayment(NOW.plusSeconds(2))).isInstanceOf(DomainRuleException.class);
    }

    @Test
    void transitionDoesNotChangeTheOriginalOrder() {
        var original = order();

        original.awaitPayment(NOW.plusSeconds(1));

        assertThat(original.status()).isEqualTo(OrderStatus.CREATED);
        assertThat(original.history()).hasSize(1);
    }

    @Test
    void customerCancellationGoesThroughCancellingAndKeepsTheReason() {
        var cancelling = order().requestCancellation(CancellationReason.CUSTOMER_REQUEST,
                TransitionTrigger.CUSTOMER_CANCELLATION_REQUESTED, TransitionActor.CUSTOMER, NOW.plusSeconds(1));
        var cancelled = cancelling.completeCancellation(TransitionTrigger.RESERVATION_RELEASED, TransitionActor.SAGA,
                NOW.plusSeconds(2));

        assertThat(cancelling.status()).isEqualTo(OrderStatus.CANCELLING);
        assertThat(cancelling.cancellationReason()).isEqualTo(CancellationReason.CUSTOMER_REQUEST);
        assertThat(cancelling.cancellationStarted()).isTrue();
        assertThat(cancelled.status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(cancelled.cancellationReason()).isEqualTo(CancellationReason.CUSTOMER_REQUEST);
        assertThat(cancelled.history()).extracting(OrderTransition::toStatus)
                .containsExactly(OrderStatus.CREATED, OrderStatus.CANCELLING, OrderStatus.CANCELLED);
        assertThat(cancelled.history()).extracting(OrderTransition::actor)
                .containsExactly(TransitionActor.HTTP_REQUEST, TransitionActor.CUSTOMER, TransitionActor.SAGA);
    }

    @Test
    void awaitingPaymentCanStartCancellation() {
        var cancelling = order().awaitPayment(NOW.plusSeconds(1)).requestCancellation(
                CancellationReason.RESERVATION_EXPIRED, TransitionTrigger.RESERVATION_EXPIRED, TransitionActor.SAGA,
                NOW.plusSeconds(2));

        assertThat(cancelling.status()).isEqualTo(OrderStatus.CANCELLING);
        assertThat(cancelling.history().getLast().fromStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
    }

    @Test
    void cancellationNeverMovesBackOrRestarts() {
        var cancelling = order().requestCancellation(CancellationReason.CUSTOMER_REQUEST,
                TransitionTrigger.CUSTOMER_CANCELLATION_REQUESTED, TransitionActor.CUSTOMER, NOW.plusSeconds(1));
        var cancelled = cancelling.completeCancellation(TransitionTrigger.RESERVATION_RELEASED, TransitionActor.SAGA,
                NOW.plusSeconds(2));

        assertThatThrownBy(() -> cancelling.awaitPayment(NOW.plusSeconds(3))).isInstanceOf(DomainRuleException.class);
        assertThatThrownBy(() -> cancelling.requestCancellation(CancellationReason.CUSTOMER_REQUEST,
                TransitionTrigger.CUSTOMER_CANCELLATION_REQUESTED, TransitionActor.CUSTOMER, NOW.plusSeconds(3)))
                .isInstanceOf(DomainRuleException.class);
        assertThatThrownBy(() -> cancelled.completeCancellation(TransitionTrigger.RESERVATION_RELEASED,
                TransitionActor.SAGA, NOW.plusSeconds(3))).isInstanceOf(DomainRuleException.class);
        assertThatThrownBy(() -> order().completeCancellation(TransitionTrigger.RESERVATION_RELEASED,
                TransitionActor.SAGA, NOW.plusSeconds(3))).isInstanceOf(DomainRuleException.class);
    }

    @Test
    void cancellingOrderRequiresAReason() {
        var order = order();

        assertThatThrownBy(() -> Order.reconstitute(order.id(), order.number(), order.idempotencyKey(),
                order.creationRequest(), order.customer(), order.shippingAddress(), order.paymentMethod(),
                order.items(), order.total(), OrderStatus.CANCELLING, null, order.history(), order.createdAt(),
                order.updatedAt(), order.version(), order.ownerSubject()))
                .isInstanceOf(DomainRuleException.class);
    }
}
