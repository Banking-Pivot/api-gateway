package com.banking.apigateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.banking.apigateway.support.GatewayIntegrationTest;
import com.banking.apigateway.support.StubService;
import com.banking.apigateway.support.TestTokens;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

/**
 * Authentication and authorization at the gateway: which requests need a token, which tokens are
 * good, which roles each path asks for and what the caller reads when it is refused.
 */
class ApiGatewaySecurityIntegrationTest extends GatewayIntegrationTest {

  private static final String CUSTOMER = "/api/v1/customers/42";

  private static void assertNoServiceWasCalled() {
    SERVICES.forEach(stub -> assertThat(stub.requests()).as(stub.name()).isEmpty());
  }

  private static WebTestClient.BodyContentSpec assertRefused(
      WebTestClient.ResponseSpec response, int status, String code, String path) {
    WebTestClient.BodyContentSpec body =
        response
            .expectStatus()
            .isEqualTo(status)
            .expectHeader()
            .contentTypeCompatibleWith(MediaType.APPLICATION_JSON)
            .expectBody()
            .jsonPath("$.code")
            .isEqualTo(code)
            .jsonPath("$.message")
            .isNotEmpty()
            .jsonPath("$.timestamp")
            .isNotEmpty()
            .jsonPath("$.path")
            .isEqualTo(path);
    assertNoServiceWasCalled();
    return body;
  }

  @Nested
  class PublicPaths {

    /** Logging in and asking for a service token cannot need a token; reading the keys neither. */
    @ParameterizedTest
    @CsvSource({"POST, /api/v1/auth/login", "POST, /api/v1/auth/service-token"})
    void reachAuthServiceWithoutToken(String method, String uri) {
      anonymous
          .method(HttpMethod.valueOf(method))
          .uri(uri)
          .contentType(MediaType.APPLICATION_JSON)
          .bodyValue("{\"username\":\"admin\",\"password\":\"secret\"}")
          .exchange()
          .expectStatus()
          .isOk()
          .expectBody()
          .jsonPath("$.service")
          .isEqualTo("auth-service")
          .jsonPath("$.uri")
          .isEqualTo(uri);

      assertThat(AUTH.requests().get(0).body()).contains("\"username\":\"admin\"");
    }

    @Test
    void publishTheKeysWithoutToken() {
      anonymous
          .get()
          .uri(JWKS_PATH)
          .exchange()
          .expectStatus()
          .isOk()
          .expectBody()
          .jsonPath("$.keys[0].kid")
          .isEqualTo("test-key-1")
          .jsonPath("$.keys[0].d")
          .doesNotExist();
    }

    /** A stale token in the client must not stop it from logging in again. */
    @Test
    void ignoreTokenThatIsNoLongerGood() {
      with(TOKENS.expiredToken("ana.perez", "USER"))
          .post()
          .uri("/api/v1/auth/login")
          .contentType(MediaType.APPLICATION_JSON)
          .bodyValue("{}")
          .exchange()
          .expectStatus()
          .isOk();
    }

    /** Only the exact operations are public: the same paths with another method are not. */
    @ParameterizedTest
    @CsvSource({
      "GET,    /api/v1/auth/login",
      "DELETE, /api/v1/auth/service-token",
      "POST,   /api/v1/auth/jwks",
      "POST,   /api/v1/auth/login/extra"
    })
    void areOnlyTheExactOperations(String method, String uri) {
      assertRefused(
          anonymous.method(HttpMethod.valueOf(method)).uri(uri).exchange(),
          401,
          "UNAUTHORIZED",
          uri);
    }
  }

  @Nested
  class Authentication {

    @ParameterizedTest
    @CsvSource({
      "GET,  /api/v1/customers/42",
      "POST, /api/v1/accounts",
      "GET,  /api/v1/credits/9/debt",
      "GET,  /api/v1/products",
      "POST, /api/v1/transactions/credit-payments",
      "GET,  /api/v1/cards/1",
      "POST, /api/v1/yanki/payments",
      "GET,  /api/v1/auth/users",
      "GET,  /api/v1/unknown"
    })
    void requestWithoutTokenIsUnauthorized(String method, String uri) {
      assertRefused(
              anonymous
                  .method(HttpMethod.valueOf(method))
                  .uri(uri)
                  .header("X-Correlation-ID", "no-token-1")
                  .exchange()
                  .expectHeader()
                  .valueEquals(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
                  .expectHeader()
                  .valueEquals("X-Correlation-ID", "no-token-1"),
              401,
              "UNAUTHORIZED",
              uri)
          .jsonPath("$.traceId")
          .isEqualTo("no-token-1");
    }

    @Test
    void expiredTokenIsUnauthorized() {
      assertInvalid(TOKENS.expiredToken("ana.perez", "USER"));
    }

    @Test
    void tokenOfAnotherIssuerIsUnauthorized() {
      assertInvalid(TOKENS.tokenFromIssuer("https://other-bank.example", "ana.perez", "ADMIN"));
    }

    /** Same key id as the real key, another private key: the signature does not verify. */
    @Test
    void tokenSignedWithAnotherKeyIsUnauthorized() {
      assertInvalid(TestTokens.withKeyId("test-key-1").token("ana.perez", "ADMIN"));
    }

    /**
     * A key id auth-service does not publish: the gateway asks again and still does not find it.
     */
    @Test
    void tokenOfAnUnknownKeyIsUnauthorized() {
      int keyCallsBefore = AUTH.permanentCalls();

      assertInvalid(TestTokens.withKeyId("forged-key").token("ana.perez", "ADMIN"));

      assertThat(AUTH.permanentCalls()).isGreaterThan(keyCallsBefore);
    }

    @ParameterizedTest
    @CsvSource({
      "not-a-token",
      // {"alg":"none"} . {"sub":"ana.perez","roles":["ADMIN"]} . no signature
      "eyJhbGciOiJub25lIn0.eyJzdWIiOiJhbmEucGVyZXoiLCJyb2xlcyI6WyJBRE1JTiJdfQ."
    })
    void malformedOrUnsignedTokenIsUnauthorized(String token) {
      assertInvalid(token);
    }

    @Test
    void anotherAuthenticationSchemeIsUnauthorized() {
      assertRefused(
          anonymous
              .get()
              .uri(CUSTOMER)
              .header(HttpHeaders.AUTHORIZATION, "Basic YWRtaW46c2VjcmV0")
              .exchange(),
          401,
          "UNAUTHORIZED",
          CUSTOMER);
    }

    /** The token goes on to the service exactly as it came. */
    @Test
    void validTokenIsForwardedUnchanged() {
      String token = TOKENS.token("ana.perez", "USER");

      with(token).get().uri(CUSTOMER).exchange().expectStatus().isOk();

      StubService.ReceivedRequest received = CUSTOMERS.requests().get(0);
      assertThat(received.headers().get(HttpHeaders.AUTHORIZATION))
          .containsExactly("Bearer " + token);
    }

    /** The keys are read once and kept: the following requests do not ask auth-service again. */
    @Test
    void keysAreFetchedOnceAndReused() {
      as("USER").get().uri(CUSTOMER).exchange().expectStatus().isOk();
      int keyCalls = AUTH.permanentCalls();

      as("USER").get().uri(CUSTOMER).exchange().expectStatus().isOk();
      as("ADMIN").get().uri(CUSTOMER).exchange().expectStatus().isOk();

      assertThat(AUTH.permanentCalls()).isEqualTo(keyCalls);
    }

    private void assertInvalid(String token) {
      assertRefused(
          with(token)
              .get()
              .uri(CUSTOMER)
              .exchange()
              .expectHeader()
              .valueEquals(HttpHeaders.WWW_AUTHENTICATE, "Bearer error=\"invalid_token\""),
          401,
          "UNAUTHORIZED",
          CUSTOMER);
    }
  }

  @Nested
  class Authorization {

    @ParameterizedTest
    @CsvSource({
      "GET,    /api/v1/auth/users",
      "POST,   /api/v1/auth/users",
      "GET,    /api/v1/auth/users/7",
      "POST,   /api/v1/auth/users/7/disable",
      "POST,   /api/v1/products",
      "PUT,    /api/v1/products/SAVINGS",
      "PATCH,  /api/v1/products/SAVINGS",
      "DELETE, /api/v1/products/SAVINGS"
    })
    void userCannotUseAdministratorPaths(String method, String uri) {
      assertRefused(
              as("USER")
                  .method(HttpMethod.valueOf(method))
                  .uri(uri)
                  .header("X-Correlation-ID", "forbidden-1")
                  .exchange()
                  .expectHeader()
                  .valueEquals("X-Correlation-ID", "forbidden-1"),
              403,
              "FORBIDDEN",
              uri)
          .jsonPath("$.traceId")
          .isEqualTo("forbidden-1");
    }

    @ParameterizedTest
    @CsvSource({
      "GET,    /api/v1/auth/users,            auth-service",
      "POST,   /api/v1/auth/users,            auth-service",
      "POST,   /api/v1/auth/users/7/disable,  auth-service",
      "POST,   /api/v1/products,              product-service",
      "PUT,    /api/v1/products/SAVINGS,      product-service",
      "DELETE, /api/v1/products/SAVINGS,      product-service",
      "GET,    /api/v1/customers/42,          customer-service"
    })
    void administratorIsAllowed(String method, String uri, String service) {
      as("ADMIN")
          .method(HttpMethod.valueOf(method))
          .uri(uri)
          .exchange()
          .expectStatus()
          .isOk()
          .expectBody()
          .jsonPath("$.service")
          .isEqualTo(service);
    }

    /** Reading the catalog is for everyone with a token; only changing it is for administrators. */
    @ParameterizedTest
    @CsvSource({"/api/v1/products", "/api/v1/products/SAVINGS"})
    void userCanReadTheProductCatalog(String uri) {
      as("USER").get().uri(uri).exchange().expectStatus().isOk();

      assertThat(PRODUCTS.requests()).hasSize(1);
    }

    /** The token account-service and credit-service call the other services with. */
    @ParameterizedTest
    @CsvSource({
      "GET, /api/v1/customers/42,           customer-service",
      "GET, /api/v1/credits?customerId=42,  credit-service",
      "GET, /api/v1/products/SAVINGS,       product-service"
    })
    void serviceTokenIsAllowedOnOrdinaryPaths(String method, String uri, String service) {
      with(TOKENS.token("account-service", "SERVICE"))
          .method(HttpMethod.valueOf(method))
          .uri(uri)
          .exchange()
          .expectStatus()
          .isOk()
          .expectBody()
          .jsonPath("$.service")
          .isEqualTo(service);
    }

    @Test
    void serviceTokenCannotUseAdministratorPaths() {
      assertRefused(
          with(TOKENS.token("account-service", "SERVICE"))
              .post()
              .uri("/api/v1/auth/users")
              .exchange(),
          403,
          "FORBIDDEN",
          "/api/v1/auth/users");
    }

    /** A token with no roles is still a valid login: ordinary paths yes, administrator paths no. */
    @Test
    void tokenWithoutRolesIsAnOrdinaryUser() {
      String token = TOKENS.tokenWithoutRoles("ana.perez");

      with(token).get().uri(CUSTOMER).exchange().expectStatus().isOk();
      CUSTOMERS.reset();
      assertRefused(
          with(token).get().uri("/api/v1/auth/users").exchange(),
          403,
          "FORBIDDEN",
          "/api/v1/auth/users");
    }

    /** Several roles in one token: one of them being ADMIN is enough. */
    @Test
    void anyOfTheRolesOfTheTokenCounts() {
      as("USER", "ADMIN").post().uri("/api/v1/products").exchange().expectStatus().isOk();
    }
  }

  @Nested
  class KeysUnavailable {

    /**
     * auth-service fails while the gateway needs a key it does not have: the token cannot be
     * checked, which is not the same as a bad token. Once auth-service answers again, so does the
     * gateway.
     */
    @Test
    void answersServiceUnavailableInsteadOfUnauthorized() {
      // The gateway has the current key from here on.
      as("USER").get().uri(CUSTOMER).exchange().expectStatus().isOk();
      CUSTOMERS.reset();
      TestTokens rotated = TestTokens.withKeyId("test-key-2");
      String token = rotated.token("ana.perez", "USER");
      AUTH.always(JWKS_PATH, 500, "{\"error\":\"down\"}");

      assertRefused(
              with(token)
                  .get()
                  .uri(CUSTOMER)
                  .header("X-Correlation-ID", "keys-down-1")
                  .exchange()
                  .expectHeader()
                  .doesNotExist(HttpHeaders.WWW_AUTHENTICATE),
              503,
              "SERVICE_UNAVAILABLE",
              CUSTOMER)
          .jsonPath("$.traceId")
          .isEqualTo("keys-down-1");

      // The key the gateway already had keeps working meanwhile.
      as("USER").get().uri(CUSTOMER).exchange().expectStatus().isOk();
      CUSTOMERS.reset();

      // auth-service is back and now publishes the new key.
      AUTH.always(JWKS_PATH, 200, rotated.jwkSet());
      with(token).get().uri(CUSTOMER).exchange().expectStatus().isOk();
    }

    /** A body that is not a JWK Set is a failure of auth-service too, not a bad token. */
    @Test
    void unreadableKeysAreServiceUnavailable() {
      String token = TestTokens.withKeyId("test-key-3").token("ana.perez", "USER");
      AUTH.always(JWKS_PATH, 200, "<html>maintenance</html>");

      assertRefused(
          with(token).get().uri(CUSTOMER).exchange(), 503, "SERVICE_UNAVAILABLE", CUSTOMER);
    }
  }
}
