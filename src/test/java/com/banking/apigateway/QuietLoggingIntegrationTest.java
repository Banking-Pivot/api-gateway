package com.banking.apigateway;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.banking.apigateway.support.GatewayIntegrationTest;
import com.banking.apigateway.support.TestTokens;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;

/**
 * The gateway answers the same with its own log lines turned off: the request line and the warnings
 * about refused tokens are only written when their level is on, and nothing else depends on them.
 */
class QuietLoggingIntegrationTest extends GatewayIntegrationTest {

  private static final String CUSTOMER = "/api/v1/customers/42";
  private static final Logger GATEWAY_LOGGER =
      (Logger) LoggerFactory.getLogger("com.banking.apigateway");

  @BeforeEach
  void turnLoggingOff() {
    GATEWAY_LOGGER.setLevel(Level.OFF);
  }

  @AfterEach
  void restoreLogging() {
    GATEWAY_LOGGER.setLevel(null);
  }

  @Test
  void routesRequestAndKeepsCorrelationId() {
    as("USER")
        .get()
        .uri(CUSTOMER)
        .header("X-Correlation-ID", "quiet-1")
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .valueEquals("X-Correlation-ID", "quiet-1");

    assertThat(CUSTOMERS.requests()).hasSize(1);
  }

  @Test
  void refusesBadTokenWithUnauthorized() {
    with("not-a-token")
        .get()
        .uri(CUSTOMER)
        .exchange()
        .expectStatus()
        .isUnauthorized()
        .expectHeader()
        .exists(HttpHeaders.WWW_AUTHENTICATE)
        .expectBody()
        .jsonPath("$.code")
        .isEqualTo("UNAUTHORIZED");

    assertThat(CUSTOMERS.requests()).isEmpty();
  }

  @Test
  void answersServiceUnavailableWhenKeysCannotBeRead() {
    String token = TestTokens.withKeyId("quiet-key").token("ana.perez", "USER");
    AUTH.always(JWKS_PATH, 500, "{\"error\":\"down\"}");

    with(token)
        .get()
        .uri(CUSTOMER)
        .exchange()
        .expectStatus()
        .isEqualTo(503)
        .expectBody()
        .jsonPath("$.code")
        .isEqualTo("SERVICE_UNAVAILABLE");

    assertThat(CUSTOMERS.requests()).isEmpty();
  }
}
