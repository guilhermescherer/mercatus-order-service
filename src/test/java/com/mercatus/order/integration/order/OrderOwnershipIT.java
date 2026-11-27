package com.mercatus.order.integration.order;

import static com.mercatus.order.support.OrderFixture.request;
import static org.assertj.core.api.Assertions.assertThat;

import com.mercatus.order.support.TestTokens;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

class OrderOwnershipIT extends OrderApiTestSupport {

    private static final String INTRUDER = TestTokens.bearer(TestTokens.otherCustomer());
    private static final String OPERATOR = TestTokens.bearer(TestTokens.operator());

    @Test
    void creatingForCustomerOfAnotherLoginIs404AndKeepsKeyFree() {
        problem(postAs(INTRUDER, "shared-key"), 404);

        assertCounts(0, 0, 0);
        assertThat(post("shared-key", request()).status()).isEqualTo(201);
    }

    @Test
    void anotherCustomerCannotReadOrCancelTheOrder() {
        var order = post("key", request()).order();
        String path = "/orders/" + order.id();

        problem(exchange(client.get().uri(path).header(HttpHeaders.AUTHORIZATION, INTRUDER)), 404);
        problem(exchange(client.post().uri(path + "/cancel").header(HttpHeaders.AUTHORIZATION, INTRUDER)), 404);

        assertThat(get(path).status()).isEqualTo(200);
        var asOperator = exchange(client.get().uri(path).header(HttpHeaders.AUTHORIZATION, OPERATOR));
        assertThat(asOperator.status()).isEqualTo(200);
        assertThat(asOperator.order().status()).isNotIn("CANCELLING", "CANCELLED");
    }

    @Test
    void replayWithKeyOfAnotherOwnerIsConflictWithoutOrderData() {
        var order = post("key", request()).order();

        var reply = postAs(INTRUDER, "key");

        problem(reply, 409);
        assertThat(reply.body()).doesNotContain(order.id().toString(), order.number());
        assertThat(post("key", request()).status()).isEqualTo(200);
    }

    @Test
    void legacyOrderWithoutOwnerIsVisibleOnlyToOperator() {
        var order = post("key", request()).order();
        jdbc.update("UPDATE orders SET owner_subject = NULL WHERE id = ?", order.id());
        String path = "/orders/" + order.id();

        problem(get(path), 404);
        assertThat(exchange(client.get().uri(path).header(HttpHeaders.AUTHORIZATION, OPERATOR)).status())
                .isEqualTo(200);
    }

    @Test
    void ownerIsRecordedOnCreation() {
        var order = post("key", request()).order();

        assertThat(jdbc.queryForObject("SELECT owner_subject FROM orders WHERE id = ?", String.class, order.id()))
                .isEqualTo(TestTokens.CUSTOMER_SUBJECT);
    }

    private Reply postAs(String authorization, String key) {
        return exchange(client.post()
                .uri("/orders")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", key)
                .header(HttpHeaders.AUTHORIZATION, authorization)
                .body(request()));
    }
}
