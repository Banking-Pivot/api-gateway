package com.banking.apigateway.support;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;

/**
 * Plays the signing side of auth-service in the tests: one RSA key pair, the JWK Set that publishes
 * its public half and tokens signed with the private half, shaped like the real ones (RS256, {@code
 * kid}, issuer {@code banking-auth}, subject, roles, one hour of life).
 */
public final class TestTokens {

  public static final String ISSUER = "banking-auth";

  private final RSAKey key;

  private TestTokens(String keyId) {
    try {
      key = new RSAKeyGenerator(2048).keyID(keyId).generate();
    } catch (JOSEException exception) {
      throw new IllegalStateException(exception);
    }
  }

  /** A new key pair published under this key id. */
  public static TestTokens withKeyId(String keyId) {
    return new TestTokens(keyId);
  }

  /** What {@code GET /api/v1/auth/jwks} answers: the public key only. */
  public String jwkSet() {
    return new JWKSet(key.toPublicJWK()).toString();
  }

  /** A valid token of this subject with these roles. */
  public String token(String subject, String... roles) {
    return sign(claims(subject, ISSUER, Instant.now().plus(Duration.ofHours(1)), List.of(roles)));
  }

  /** A token whose life ended an hour ago. */
  public String expiredToken(String subject, String... roles) {
    return sign(claims(subject, ISSUER, Instant.now().minus(Duration.ofHours(1)), List.of(roles)));
  }

  /** A token another issuer signed with the same key. */
  public String tokenFromIssuer(String issuer, String subject, String... roles) {
    return sign(claims(subject, issuer, Instant.now().plus(Duration.ofHours(1)), List.of(roles)));
  }

  /** A valid token without the roles claim. */
  public String tokenWithoutRoles(String subject) {
    return sign(claims(subject, ISSUER, Instant.now().plus(Duration.ofHours(1)), null));
  }

  private static JWTClaimsSet claims(
      String subject, String issuer, Instant expiresAt, List<String> roles) {
    JWTClaimsSet.Builder claims =
        new JWTClaimsSet.Builder()
            .issuer(issuer)
            .subject(subject)
            .issueTime(Date.from(expiresAt.minus(Duration.ofHours(1))))
            .expirationTime(Date.from(expiresAt))
            .jwtID(UUID.randomUUID().toString());
    if (roles != null) {
      claims.claim("roles", roles);
    }
    return claims.build();
  }

  private String sign(JWTClaimsSet claims) {
    try {
      SignedJWT token =
          new SignedJWT(
              new JWSHeader.Builder(JWSAlgorithm.RS256)
                  .keyID(key.getKeyID())
                  .type(JOSEObjectType.JWT)
                  .build(),
              claims);
      token.sign(new RSASSASigner(key));
      return token.serialize();
    } catch (JOSEException exception) {
      throw new IllegalStateException(exception);
    }
  }
}
