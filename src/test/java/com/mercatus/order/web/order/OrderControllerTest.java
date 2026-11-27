package com.mercatus.order.web.order;

import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import com.mercatus.order.application.exception.DependencyContractException;
import com.mercatus.order.application.exception.DependencyUnavailableException;
import com.mercatus.order.application.exception.ResourceNotFoundException;
import com.mercatus.order.application.exception.StateConflictException;
import com.mercatus.order.application.order.port.in.CancelOrderUseCase;
import com.mercatus.order.application.order.port.in.CreateOrderUseCase;
import com.mercatus.order.application.order.port.in.GetOrderUseCase;
import com.mercatus.order.domain.order.CancellationReason;
import com.mercatus.order.domain.order.TransitionActor;
import com.mercatus.order.domain.order.TransitionTrigger;
import com.mercatus.order.web.config.CorrelationIdFilter;
import com.mercatus.order.web.config.JsonConfig;
import org.springframework.dao.OptimisticLockingFailureException;
import com.mercatus.order.web.error.ApiExceptionHandler;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

import static com.mercatus.order.support.OrderFixture.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(OutputCaptureExtension.class)
class OrderControllerTest {

    private static final JsonMapper JSON = strictMapper();
    private final CreateOrderUseCase create = mock(CreateOrderUseCase.class);
    private static final UsernamePasswordAuthenticationToken CUSTOMER_LOGIN =
            UsernamePasswordAuthenticationToken.authenticated(OWNER, null,
                    List.of(new SimpleGrantedAuthority("ROLE_CUSTOMER")));
    private final GetOrderUseCase getOrder = mock(GetOrderUseCase.class);
    private final CancelOrderUseCase cancelOrder = mock(CancelOrderUseCase.class);
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new OrderController(create, getOrder, cancelOrder))
                .setControllerAdvice(new ApiExceptionHandler())
                .setMessageConverters(new JacksonJsonHttpMessageConverter(JSON))
                .addFilters(new CorrelationIdFilter())
                .defaultRequest(get("/").principal(CUSTOMER_LOGIN))
                .build();
    }

    @Test
    void createdAndReplayResponsesContainContextPathAndNeverExposeKeyOrSensitiveLogs(CapturedOutput output) throws Exception {
        var order = order();
        when(create.create(argThat(c -> c != null && c.idempotencyKey().equals("secret-idempotency-key"))))
                .thenReturn(new CreateOrderUseCase.Result(order, true),
                        new CreateOrderUseCase.Result(order, false));

        mvc.perform(
                post("/api/v1/orders")
                        .contextPath("/api/v1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Idempotency-Key", "secret-idempotency-key")
                        .header("X-Correlation-Id", "correlation-test")
                        .content(JSON.writeValueAsString(request()))
        )
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/api/v1/orders/" + order.id()))
                .andExpect(header().string("X-Correlation-Id", "correlation-test"))
                .andExpect(jsonPath("$.status").value("CREATED"))
                .andExpect(jsonPath("$.history[0].actor").value("HTTP_REQUEST"))
                .andExpect(jsonPath("$.idempotencyKey").doesNotExist())
                .andExpect(jsonPath("$.creationRequest").doesNotExist());

        mvc.perform(
                post("/api/v1/orders")
                        .contextPath("/api/v1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Idempotency-Key", "secret-idempotency-key")
                        .content(JSON.writeValueAsString(request()))
        )
                .andExpect(status().isOk())
                .andExpect(header().string("Location", "/api/v1/orders/" + order.id()));

        assertThat(output.getAll()).doesNotContain("secret-idempotency-key", "customer@example.com", "Example Street");
    }

    @ParameterizedTest
    @MethodSource("invalidBodies")
    void invalidInputIs400WithoutCallingUseCase(String body) throws Exception {
        mvc.perform(
                post("/orders")
                        .header("Idempotency-Key", "key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body)
        )
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"));

        verifyNoInteractions(create, getOrder);
    }

    static Stream<String> invalidBodies() {
        String base = JSON.writeValueAsString(request());

        return Stream.of("{", "null", "{}", base.replace("\"PIX\"", "\"CASH\""),
                base.replace("\"PIX\"", "0"),
                base.replace("\"quantity\":2", "\"quantity\":0"), base.replace("\"quantity\":2", "\"quantity\":-1"),
                base.replace("\"quantity\":2", "\"quantity\":1.5"), base.replace("\"quantity\":2", "\"quantity\":\"2\""),
                base.replace("\"quantity\":2", "\"quantity\":null"), base.replace("\"quantity\":2", "\"quantity\":true"),
                base.replace("\"quantity\":2", "\"quantity\":9223372036854775808"),
                base.replace("\"skuCode\":\"A\"", "\"skuCode\":42"),
                base.replace("\"skuCode\":\"A\"", "\"price\":42,\"skuCode\":\"A\""),
                base.replace(CUSTOMER.toString(), "bad-uuid"),
                base.replace("\"paymentMethod\":\"PIX\",", ""),
                "{\"total\":0," + base.substring(1),
                JSON.writeValueAsString(Map.of("customerId", CUSTOMER, "addressId", ADDRESS, "paymentMethod", "PIX", "items", List.of())),
                "{\"customerId\":\"" + CUSTOMER + "\",\"addressId\":\"" + ADDRESS + "\",\"paymentMethod\":\"PIX\",\"items\":[null]}");
    }

    @Test
    void missingHeaderIs400AndRepeatedSkuIs422() throws Exception {
        mvc.perform(
                post("/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(request()))
        )
                .andExpect(status().isBadRequest());
        var duplicate = Map.of("customerId", CUSTOMER, "addressId", ADDRESS, "paymentMethod", "PIX", "items",
                List.of(Map.of("skuCode", "A", "quantity", 1), Map.of("skuCode", "A", "quantity", 2)));

        mvc.perform(
                post("/orders")
                        .header("Idempotency-Key", "key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(duplicate))
        )
                .andExpect(status().isUnprocessableEntity());

        verifyNoInteractions(create, getOrder);
    }

    @Test
    void getUsesOnlyLocalUseCaseAndMalformedIdIs400() throws Exception {
        var order = order();
        when(getOrder.get(eq(order.id()), any())).thenReturn(order);

        mvc.perform(
                get("/orders/" + order.id())
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.number").value(order.number()));

        mvc.perform(
                get("/orders/not-a-uuid")
        )
                .andExpect(status().isBadRequest());

        mvc.perform(
                get("/orders/1-1-1-1-1")
        )
                .andExpect(status().isBadRequest());

        verifyNoInteractions(create);
    }

    @Test
    void cancelAnswers202WhileCancellingAnd200WhenCancelled() throws Exception {
        var cancelling = order().requestCancellation(CancellationReason.CUSTOMER_REQUEST,
                TransitionTrigger.CUSTOMER_CANCELLATION_REQUESTED, TransitionActor.CUSTOMER, NOW.plusSeconds(1));
        var cancelled = order().requestCancellation(CancellationReason.CUSTOMER_REQUEST,
                        TransitionTrigger.CUSTOMER_CANCELLATION_REQUESTED, TransitionActor.CUSTOMER, NOW.plusSeconds(1))
                .completeCancellation(TransitionTrigger.RESERVATION_RELEASED, TransitionActor.SAGA, NOW.plusSeconds(2));
        when(cancelOrder.cancel(eq(cancelling.id()), any())).thenReturn(new CancelOrderUseCase.Result(cancelling, false));
        when(cancelOrder.cancel(eq(cancelled.id()), any())).thenReturn(new CancelOrderUseCase.Result(cancelled, true));

        mvc.perform(post("/orders/" + cancelling.id() + "/cancel"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("CANCELLING"))
                .andExpect(jsonPath("$.cancellationReason").value("CUSTOMER_REQUEST"))
                .andExpect(jsonPath("$.history[1].actor").value("CUSTOMER"));

        mvc.perform(post("/orders/" + cancelled.id() + "/cancel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));
    }

    @Test
    void cancelMapsMissingOrderConflictAndMalformedId() throws Exception {
        UUID missing = UUID.randomUUID();
        UUID contended = UUID.randomUUID();
        when(cancelOrder.cancel(eq(missing), any())).thenThrow(new ResourceNotFoundException("Order not found"));
        when(cancelOrder.cancel(eq(contended), any())).thenThrow(new OptimisticLockingFailureException("changed"));

        mvc.perform(post("/orders/" + missing + "/cancel")).andExpect(status().isNotFound());
        mvc.perform(post("/orders/" + contended + "/cancel")).andExpect(status().isConflict());
        mvc.perform(post("/orders/not-a-uuid/cancel")).andExpect(status().isBadRequest());
    }

    @Test
    void dependencyAndConflictErrorsAreProblemDetailsWithSafeMessages() throws Exception {
        List<RuntimeException> exceptions = List.of(new ResourceNotFoundException("Resource not found"),
                new StateConflictException("Conflicting request"), new DependencyContractException("Incompatible response"),
                new DependencyUnavailableException("Dependency unavailable"));
        int[] statuses = {404, 409, 502, 503};

        for (int i = 0; i < exceptions.size(); i++) {
            reset(create);
            when(create.create(argThat(c -> c != null && c.idempotencyKey().equals("key")))).thenThrow(exceptions.get(i));

            mvc.perform(
                    post("/orders")
                            .header("Idempotency-Key", "key")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(JSON.writeValueAsString(request()))
            )
                    .andExpect(status().is(statuses[i]))
                    .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                    .andExpect(jsonPath("$.status").value(statuses[i]));
        }
    }

    private static JsonMapper strictMapper() {
        try (var context = new AnnotationConfigApplicationContext(JsonConfig.class)) {
            var builder = JsonMapper.builder();
            context.getBean(JsonMapperBuilderCustomizer.class).customize(builder);

            return builder.build();
        }
    }
}
