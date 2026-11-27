package com.banking.apigateway.security;

import io.netty.channel.ChannelOption;
import java.util.Collection;
import java.util.List;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cloud.client.loadbalancer.reactive.LoadBalancedExchangeFilterFunction;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.ReactiveJwtAuthenticationConverter;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.context.NoOpServerSecurityContextRepository;
import org.springframework.security.web.server.savedrequest.NoOpServerRequestCache;
import org.springframework.security.web.server.util.matcher.AndServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.NegatedServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

/**
 * Authentication and authorization of the banking APIs, in one place for every service: the gateway
 * checks the JWT of each request before routing it.
 *
 * <ul>
 *   <li>Public: logging in, asking for a service token and reading the public keys. Paths outside
 *       {@code /api/v1/} are not routed anywhere and stay as they were.
 *   <li>{@code ADMIN} only: managing users, and changing the product catalog.
 *   <li>Everything else under {@code /api/v1/}: any valid token.
 * </ul>
 *
 * <p>A token is valid when it is signed (RS256) with a key auth-service publishes, its issuer is
 * the expected one and it has not expired. The {@code Authorization} header goes on to the service
 * unchanged. Nothing is kept between requests: no session, no CSRF token.
 */
@Configuration
@EnableWebFluxSecurity
@EnableConfigurationProperties(GatewaySecurityProperties.class)
public class SecurityConfiguration {

  static final String ADMIN = "ADMIN";
  private static final String ROLES_CLAIM = "roles";
  private static final String ROLE_PREFIX = "ROLE_";
  private static final String PRODUCTS = "/api/v1/products/**";

  /**
   * The rules for the paths that need a token.
   *
   * @param http builder of the filter chain
   * @param decoder checks a token and reads its claims
   * @param rejections answers of the gateway when it refuses a request
   * @return the security filter chain of the protected paths
   */
  @Bean
  public SecurityWebFilterChain apiSecurity(
      ServerHttpSecurity http, ReactiveJwtDecoder decoder, TokenRejectionHandler rejections) {
    return http.securityMatcher(protectedPaths())
        .authorizeExchange(
            exchanges ->
                exchanges
                    .pathMatchers("/api/v1/auth/users/**")
                    .hasRole(ADMIN)
                    .pathMatchers(HttpMethod.POST, PRODUCTS)
                    .hasRole(ADMIN)
                    .pathMatchers(HttpMethod.PUT, PRODUCTS)
                    .hasRole(ADMIN)
                    .pathMatchers(HttpMethod.PATCH, PRODUCTS)
                    .hasRole(ADMIN)
                    .pathMatchers(HttpMethod.DELETE, PRODUCTS)
                    .hasRole(ADMIN)
                    .anyExchange()
                    .authenticated())
        .oauth2ResourceServer(
            server ->
                server
                    .jwt(jwt -> jwt.jwtDecoder(decoder).jwtAuthenticationConverter(roleConverter()))
                    .authenticationEntryPoint(rejections)
                    .authenticationFailureHandler(rejections)
                    .accessDeniedHandler(rejections))
        .exceptionHandling(
            handling ->
                handling.authenticationEntryPoint(rejections).accessDeniedHandler(rejections))
        .csrf(ServerHttpSecurity.CsrfSpec::disable)
        .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
        .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
        .logout(ServerHttpSecurity.LogoutSpec::disable)
        .requestCache(cache -> cache.requestCache(NoOpServerRequestCache.getInstance()))
        .securityContextRepository(NoOpServerSecurityContextRepository.getInstance())
        .build();
  }

  /**
   * Decoder that verifies the signature with the keys of auth-service, found through the load
   * balancer, and then the issuer and the dates of the token. The keys are fetched on the first
   * token and again when a token names a key the gateway does not know yet.
   *
   * @param properties where the keys are and which issuer to expect
   * @param loadBalancer resolves the service name of the key location to an instance
   * @return the decoder
   */
  @Bean
  public ReactiveJwtDecoder jwtDecoder(
      GatewaySecurityProperties properties, LoadBalancedExchangeFilterFunction loadBalancer) {
    HttpClient http =
        HttpClient.create()
            .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) properties.keyTimeout().toMillis())
            .responseTimeout(properties.keyTimeout());
    WebClient keys =
        WebClient.builder()
            .clientConnector(new ReactorClientHttpConnector(http))
            .filter(loadBalancer)
            .build();
    NimbusReactiveJwtDecoder decoder =
        NimbusReactiveJwtDecoder.withJwkSetUri(properties.jwkSetUri().toString())
            .jwsAlgorithm(SignatureAlgorithm.RS256)
            .webClient(keys)
            .build();
    decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(properties.issuer()));
    return token -> keysUnavailableIsNotBadToken(decoder, token);
  }

  // A bad token fails with BadJwtException and gets a 401. Anything else means the token could not
  // be checked (auth-service down, no instance, keys unreadable): a JwtException that is not "bad"
  // becomes a 503 in TokenRejectionHandler.
  private static Mono<Jwt> keysUnavailableIsNotBadToken(ReactiveJwtDecoder decoder, String token) {
    return Mono.defer(() -> decoder.decode(token))
        .onErrorMap(
            failure -> !(failure instanceof JwtException),
            failure -> new JwtException("The keys of auth-service could not be obtained", failure));
  }

  // Under /api/v1/ and not one of the three public operations of auth-service.
  private static ServerWebExchangeMatcher protectedPaths() {
    ServerWebExchangeMatcher open =
        ServerWebExchangeMatchers.matchers(
            ServerWebExchangeMatchers.pathMatchers(
                HttpMethod.POST, "/api/v1/auth/login", "/api/v1/auth/service-token"),
            ServerWebExchangeMatchers.pathMatchers(HttpMethod.GET, "/api/v1/auth/jwks"));
    return new AndServerWebExchangeMatcher(
        ServerWebExchangeMatchers.pathMatchers("/api/v1/**"),
        new NegatedServerWebExchangeMatcher(open));
  }

  // The "roles" claim (["ADMIN", "USER"]) becomes the authorities ROLE_ADMIN, ROLE_USER.
  private static ReactiveJwtAuthenticationConverter roleConverter() {
    ReactiveJwtAuthenticationConverter converter = new ReactiveJwtAuthenticationConverter();
    converter.setJwtGrantedAuthoritiesConverter(jwt -> Flux.fromIterable(roles(jwt)));
    return converter;
  }

  private static Collection<GrantedAuthority> roles(Jwt jwt) {
    List<String> roles = jwt.getClaimAsStringList(ROLES_CLAIM);
    if (roles == null) {
      return List.of();
    }
    return roles.stream()
        .<GrantedAuthority>map(role -> new SimpleGrantedAuthority(ROLE_PREFIX + role))
        .toList();
  }
}
