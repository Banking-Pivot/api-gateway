package com.banking.apigateway.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.banking.apigateway.support.TestTokens;
import java.net.ConnectException;
import java.net.URI;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.client.loadbalancer.reactive.LoadBalancedExchangeFilterFunction;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.web.reactive.function.client.ClientResponse;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/**
 * The decoder alone, with the load balancer replaced: where it looks for the keys and how it tells
 * "the token is bad" from "the token could not be checked".
 */
class SecurityConfigurationTest {

  private static final GatewaySecurityProperties PROPERTIES =
      new GatewaySecurityProperties(
          URI.create("http://auth-service/api/v1/auth/jwks"),
          TestTokens.ISSUER,
          Duration.ofSeconds(2));
  private static final TestTokens TOKENS = TestTokens.withKeyId("unit-key");

  private final SecurityConfiguration configuration = new SecurityConfiguration();

  @Test
  void asksTheLoadBalancerForTheKeysOfAuthService() {
    AtomicReference<URI> asked = new AtomicReference<>();
    ReactiveJwtDecoder decoder =
        configuration.jwtDecoder(
            PROPERTIES,
            answering(
                asked,
                ClientResponse.create(HttpStatus.OK)
                    .header("Content-Type", "application/json")
                    .body(TOKENS.jwkSet())
                    .build()));

    StepVerifier.create(decoder.decode(TOKENS.token("ana.perez", "USER", "ADMIN")))
        .assertNext(
            jwt -> {
              assertThat(jwt.getSubject()).isEqualTo("ana.perez");
              assertThat(jwt.getClaimAsStringList("roles")).containsExactly("USER", "ADMIN");
            })
        .verifyComplete();
    assertThat(asked.get()).hasToString("http://auth-service/api/v1/auth/jwks");
  }

  /** auth-service stopped and Eureka has not noticed yet: the connection is refused. */
  @Test
  void refusedConnectionIsNotBadToken() {
    LoadBalancedExchangeFilterFunction refused =
        (request, next) -> Mono.error(new ConnectException("Connection refused"));
    ReactiveJwtDecoder decoder = configuration.jwtDecoder(PROPERTIES, refused);

    StepVerifier.create(decoder.decode(TOKENS.token("ana.perez", "USER")))
        .expectErrorSatisfies(SecurityConfigurationTest::assertKeysUnavailable)
        .verify();
  }

  /** No instance of auth-service in the registry: the load balancer itself answers 503. */
  @Test
  void noInstanceOfAuthServiceIsNotBadToken() {
    ReactiveJwtDecoder decoder =
        configuration.jwtDecoder(
            PROPERTIES,
            answering(
                new AtomicReference<>(),
                ClientResponse.create(HttpStatus.SERVICE_UNAVAILABLE).build()));

    StepVerifier.create(decoder.decode(TOKENS.token("ana.perez", "USER")))
        .expectErrorSatisfies(SecurityConfigurationTest::assertKeysUnavailable)
        .verify();
  }

  /** Text that is not a JWT never reaches auth-service. */
  @Test
  void malformedTokenIsBadTokenWithoutAskingForKeys() {
    AtomicReference<URI> asked = new AtomicReference<>();
    ReactiveJwtDecoder decoder =
        configuration.jwtDecoder(
            PROPERTIES, answering(asked, ClientResponse.create(HttpStatus.OK).build()));

    StepVerifier.create(decoder.decode("not-a-token")).expectError(BadJwtException.class).verify();
    assertThat(asked.get()).isNull();
  }

  private static void assertKeysUnavailable(Throwable failure) {
    assertThat(failure).isInstanceOf(JwtException.class).isNotInstanceOf(BadJwtException.class);
    assertThat(failure).hasMessageContaining("keys of auth-service");
  }

  private static LoadBalancedExchangeFilterFunction answering(
      AtomicReference<URI> asked, ClientResponse response) {
    return (request, next) -> {
      asked.set(request.url());
      return Mono.just(response);
    };
  }
}
