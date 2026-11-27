package com.banking.apigateway.security;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code gateway.security.*} settings, served by the Config Server ({@code api-gateway.yml}).
 *
 * @param jwkSetUri where auth-service publishes the public keys its tokens are signed with; the
 *     host is the name auth-service registers in Eureka, resolved by the load balancer
 * @param issuer value the {@code iss} claim of a token must have
 * @param keyTimeout longest wait for auth-service when the keys are fetched
 */
@ConfigurationProperties("gateway.security")
public record GatewaySecurityProperties(
    @DefaultValue("http://auth-service/api/v1/auth/jwks") URI jwkSetUri,
    @DefaultValue("banking-auth") String issuer,
    @DefaultValue("2s") Duration keyTimeout) {}
