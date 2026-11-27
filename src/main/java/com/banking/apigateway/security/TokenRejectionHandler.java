package com.banking.apigateway.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.server.ServerAuthenticationEntryPoint;
import org.springframework.security.web.server.WebFilterExchange;
import org.springframework.security.web.server.authentication.ServerAuthenticationFailureHandler;
import org.springframework.security.web.server.authorization.ServerAccessDeniedHandler;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * What the gateway answers when it does not let a request through.
 *
 * <ul>
 *   <li>401 {@code UNAUTHORIZED}: no token, or one that is malformed, expired, from another issuer
 *       or not signed by auth-service.
 *   <li>403 {@code FORBIDDEN}: a valid token whose roles do not allow the request.
 *   <li>503 {@code SERVICE_UNAVAILABLE}: the token could not be checked because auth-service did
 *       not give its keys. The token may be perfectly good, so it is not a 401.
 * </ul>
 *
 * <p>The reason a token was refused goes to the log, not to the caller.
 */
@Component
public class TokenRejectionHandler
    implements ServerAuthenticationEntryPoint,
        ServerAccessDeniedHandler,
        ServerAuthenticationFailureHandler {

  private static final Logger LOG = LoggerFactory.getLogger(TokenRejectionHandler.class);

  private final ErrorResponseWriter errors;

  public TokenRejectionHandler(ErrorResponseWriter errors) {
    this.errors = errors;
  }

  /**
   * Answers 401 to a request without a usable token.
   *
   * @param exchange the current request and response
   * @param failure why the request is not authenticated
   * @return completion of the answer
   */
  @Override
  public Mono<Void> commence(ServerWebExchange exchange, AuthenticationException failure) {
    boolean tokenSent =
        exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION) != null;
    if (tokenSent && LOG.isWarnEnabled()) {
      LOG.warn(
          "{} {} refused: {}",
          exchange.getRequest().getMethod(),
          exchange.getRequest().getPath().value(),
          failure.getMessage());
    }
    exchange
        .getResponse()
        .getHeaders()
        .set(HttpHeaders.WWW_AUTHENTICATE, tokenSent ? "Bearer error=\"invalid_token\"" : "Bearer");
    return errors.write(
        exchange,
        HttpStatus.UNAUTHORIZED,
        "UNAUTHORIZED",
        tokenSent
            ? "The access token is not valid or has expired."
            : "An access token is required: Authorization: Bearer <token>.");
  }

  /**
   * Answers 403 to a valid token without the role the request needs.
   *
   * @param exchange the current request and response
   * @param denied the refused access
   * @return completion of the answer
   */
  @Override
  public Mono<Void> handle(ServerWebExchange exchange, AccessDeniedException denied) {
    return errors.write(
        exchange,
        HttpStatus.FORBIDDEN,
        "FORBIDDEN",
        "The access token does not allow this operation.");
  }

  /**
   * Answers a token that failed its check: 503 when the check itself could not be done, 401
   * otherwise.
   *
   * @param webFilterExchange the current request and response
   * @param failure why the authentication failed
   * @return completion of the answer
   */
  @Override
  public Mono<Void> onAuthenticationFailure(
      WebFilterExchange webFilterExchange, AuthenticationException failure) {
    ServerWebExchange exchange = webFilterExchange.getExchange();
    if (failure instanceof AuthenticationServiceException) {
      if (LOG.isWarnEnabled()) {
        LOG.warn("Tokens cannot be checked: {}", rootMessage(failure));
      }
      return errors.write(
          exchange,
          HttpStatus.SERVICE_UNAVAILABLE,
          "SERVICE_UNAVAILABLE",
          "Access tokens cannot be verified right now. Try again shortly.");
    }
    return commence(exchange, failure);
  }

  private static String rootMessage(Throwable failure) {
    Throwable cause = failure;
    while (cause.getCause() != null && cause.getCause() != cause) {
      cause = cause.getCause();
    }
    return cause.getClass().getSimpleName() + ": " + cause.getMessage();
  }
}
