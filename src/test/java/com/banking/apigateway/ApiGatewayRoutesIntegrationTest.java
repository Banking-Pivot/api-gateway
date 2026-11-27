package com.banking.apigateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.banking.apigateway.support.GatewayIntegrationTest;
import com.banking.apigateway.support.StubService;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

/**
 * Routing: each path reaches its service unchanged, with a valid token. What happens without one is
 * in {@link ApiGatewaySecurityIntegrationTest}.
 */
class ApiGatewayRoutesIntegrationTest extends GatewayIntegrationTest {

  /** Client logged in as an ordinary user. */
  private WebTestClient gateway;

  @BeforeEach
  void logIn() {
    gateway = as("USER");
  }

  @Test
  void loadsItsRoutesFromTheConfigServer() {
    assertThat(CONFIG_SERVER.requestedPaths()).contains("/api-gateway/default");
  }

  /** The service receives the same method, path and query the client sent to the gateway. */
  @ParameterizedTest
  @CsvSource({
    "GET,  /api/v1/customers,                                                  customer-service",
    "POST, /api/v1/customers,                                                  customer-service",
    "GET,  /api/v1/customers/42,                                               customer-service",
    "GET,  /api/v1/accounts/7/movements?size=10,                               account-service",
    "POST, /api/v1/accounts/7/transfers,                                       account-service",
    "GET,  /api/v1/accounts/reports/products?from=2026-01-01&to=2026-01-31,    account-service",
    "GET,  /api/v1/credits?customerId=42&type=CREDIT_CARD&status=ACTIVE&size=1, credit-service",
    "POST, /api/v1/credits/9/payments,                                         credit-service",
    "GET,  /api/v1/products?type=SAVINGS,                                      product-service",
    "GET,  /api/v1/auth/me,                                                    auth-service"
  })
  void routesEachPathToItsService(String method, String uri, String service) {
    gateway
        .method(HttpMethod.valueOf(method))
        .uri(uri)
        .exchange()
        .expectStatus()
        .isOk()
        .expectBody()
        .jsonPath("$.service")
        .isEqualTo(service)
        .jsonPath("$.method")
        .isEqualTo(method)
        .jsonPath("$.uri")
        .isEqualTo(uri);

    SERVICES.stream()
        .filter(stub -> !stub.name().equals(service))
        .forEach(stub -> assertThat(stub.requests()).as(stub.name()).isEmpty());
  }

  /**
   * Optimistic locking of customer-service travels through the gateway: the If-Match header and the
   * body go to the service, its status, ETag and error body come back unchanged.
   */
  @Test
  void forwardsHeadersBodyAndStatusBothWays() {
    CUSTOMERS.respondWith(
        412, Map.of("ETag", "\"v2\""), "{\"code\":\"CUSTOMER_VERSION_CONFLICT\"}");

    gateway
        .put()
        .uri("/api/v1/customers/42")
        .header("If-Match", "\"v1\"")
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue("{\"name\":\"Ana Perez\"}")
        .exchange()
        .expectStatus()
        .isEqualTo(412)
        .expectHeader()
        .valueEquals("ETag", "\"v2\"")
        .expectBody()
        .jsonPath("$.code")
        .isEqualTo("CUSTOMER_VERSION_CONFLICT");

    StubService.ReceivedRequest received = CUSTOMERS.requests().get(0);
    assertThat(received.headers().getFirst("If-Match")).isEqualTo("\"v1\"");
    assertThat(received.body()).isEqualTo("{\"name\":\"Ana Perez\"}");
  }

  /** The identifier the caller sends reaches the service and comes back, once. */
  @Test
  void forwardsTheCorrelationIdentifierAndReturnsIt() {
    CUSTOMERS.respondWith(200, Map.of("X-Correlation-ID", "order-2026.11_20-A"), "{}");

    gateway
        .get()
        .uri("/api/v1/customers/42")
        .header("X-Correlation-ID", "order-2026.11_20-A")
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .valueEquals("X-Correlation-ID", "order-2026.11_20-A");

    assertThat(CUSTOMERS.requests().get(0).headers().get("X-Correlation-ID"))
        .containsExactly("order-2026.11_20-A");
  }

  /**
   * Without a usable identifier the gateway creates one: the same for the service and the caller.
   */
  @ParameterizedTest
  @ValueSource(strings = {"", "two words", "{\"injected\":true}"})
  void createsTheCorrelationIdentifierWhenTheCallerSendsNoUsableOne(String received) {
    WebTestClient.RequestHeadersSpec<?> request = gateway.get().uri("/api/v1/accounts/7");
    if (!received.isEmpty()) {
      request = request.header("X-Correlation-ID", received);
    }

    String returned =
        request
            .exchange()
            .expectStatus()
            .isOk()
            .returnResult(Void.class)
            .getResponseHeaders()
            .getFirst("X-Correlation-ID");

    assertThat(returned).matches("[0-9a-f-]{36}");
    assertThat(ACCOUNTS.requests().get(0).headers().get("X-Correlation-ID"))
        .containsExactly(returned);
  }

  /** An answer of the gateway itself carries the identifier too. */
  @Test
  void returnsTheCorrelationIdentifierWhenNoRouteMatches() {
    anonymous
        .get()
        .uri("/loans")
        .header("X-Correlation-ID", "no-route-1")
        .exchange()
        .expectStatus()
        .isNotFound()
        .expectHeader()
        .valueEquals("X-Correlation-ID", "no-route-1");
  }

  /**
   * Only the APIs are published; a path that merely starts like one is not, with or without a
   * token.
   */
  @ParameterizedTest
  @ValueSource(strings = {"/", "/loans", "/customersX", "/actuator/env", "/v3/api-docs"})
  void answersNotFoundForAnyOtherPath(String uri) {
    anonymous
        .get()
        .uri(uri)
        .exchange()
        .expectStatus()
        .isNotFound()
        .expectBody()
        .consumeWith(body -> {});

    SERVICES.forEach(stub -> assertThat(stub.requests()).as(stub.name()).isEmpty());
  }
}
