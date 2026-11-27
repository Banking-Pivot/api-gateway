package com.banking.apigateway.support;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.reactive.server.WebTestClient;

/**
 * Boots the gateway on a random port with its real {@code spring.config.import}. A stub Config
 * Server serves the routes and security settings of {@code stub-config/api-gateway.yml}, and stub
 * services stand in for the real ones, found by the load balancer through the simple discovery
 * client instead of Eureka. The stub of auth-service also publishes the public key of {@link
 * #TOKENS}, which signs the tokens of the tests.
 *
 * <p>Everything starts once, before any Spring context, and every test class shares it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public abstract class GatewayIntegrationTest {

  protected static final String JWKS_PATH = "/api/v1/auth/jwks";
  protected static final TestTokens TOKENS = TestTokens.withKeyId("test-key-1");
  protected static final StubService CUSTOMERS = StubService.start("customer-service");
  protected static final StubService ACCOUNTS = StubService.start("account-service");
  protected static final StubService CREDITS = StubService.start("credit-service");
  protected static final StubService PRODUCTS = StubService.start("product-service");
  protected static final StubService AUTH = StubService.start("auth-service");
  protected static final List<StubService> SERVICES =
      List.of(CUSTOMERS, ACCOUNTS, CREDITS, PRODUCTS, AUTH);
  protected static final StubConfigServer CONFIG_SERVER;

  static {
    AUTH.always(JWKS_PATH, 200, TOKENS.jwkSet());
    Map<String, String> properties = new HashMap<>(yaml("stub-config/api-gateway.yml"));
    SERVICES.forEach(
        service ->
            properties.put(
                "spring.cloud.discovery.client.simple.instances." + service.name() + "[0].uri",
                service.url()));
    CONFIG_SERVER = StubConfigServer.start(properties);
    // Read by application.yaml: configserver:${CONFIG_SERVER_URL:http://localhost:8888}
    System.setProperty("CONFIG_SERVER_URL", CONFIG_SERVER.url());
  }

  @LocalServerPort private int port;

  /** Client of the gateway that sends no token. */
  protected WebTestClient anonymous;

  @BeforeEach
  protected void startClean() {
    SERVICES.forEach(StubService::reset);
    AUTH.always(JWKS_PATH, 200, TOKENS.jwkSet());
    anonymous = WebTestClient.bindToServer().baseUrl("http://localhost:" + port).build();
  }

  /** Client of the gateway that sends this token on every request. */
  protected WebTestClient with(String token) {
    return anonymous.mutate().defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + token).build();
  }

  /** Client of the gateway logged in as a user with these roles. */
  protected WebTestClient as(String... roles) {
    return with(TOKENS.token("ana.perez", roles));
  }

  private static Map<String, String> yaml(String resource) {
    YamlPropertiesFactoryBean factory = new YamlPropertiesFactoryBean();
    factory.setResources(new ClassPathResource(resource));
    Map<String, String> values = new HashMap<>();
    factory.getObject().forEach((key, value) -> values.put(key.toString(), value.toString()));
    return values;
  }
}
