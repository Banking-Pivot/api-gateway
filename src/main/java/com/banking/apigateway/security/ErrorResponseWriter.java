package com.banking.apigateway.security;

import com.banking.apigateway.filter.CorrelationIdFilter;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/**
 * Writes the answers the gateway gives by itself when it refuses a request, in the same JSON shape
 * the services use for their errors ({@code ErrorResponse}: code, message, timestamp, path and
 * traceId), so a client reads every error of the API the same way.
 */
@Component
public class ErrorResponseWriter {

  private final JsonMapper json;

  public ErrorResponseWriter(JsonMapper json) {
    this.json = json;
  }

  /**
   * Ends the request with a status and the error body.
   *
   * @param exchange the current request and response
   * @param status status of the answer
   * @param code stable identifier of the error
   * @param message explanation for a person
   * @return completion of the answer
   */
  public Mono<Void> write(
      ServerWebExchange exchange, HttpStatus status, String code, String message) {
    ServerHttpResponse response = exchange.getResponse();
    if (response.isCommitted()) {
      return Mono.empty();
    }
    Map<String, String> body = new LinkedHashMap<>();
    body.put("code", code);
    body.put("message", message);
    body.put("timestamp", Instant.now().truncatedTo(ChronoUnit.MILLIS).toString());
    body.put("path", exchange.getRequest().getPath().value());
    // CorrelationIdFilter runs first and leaves the identifier in the request it passes on.
    String traceId = exchange.getRequest().getHeaders().getFirst(CorrelationIdFilter.HEADER);
    if (traceId != null) {
      body.put("traceId", traceId);
    }
    byte[] bytes = json.writeValueAsString(body).getBytes(StandardCharsets.UTF_8);
    response.setStatusCode(status);
    response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
    response.getHeaders().setContentLength(bytes.length);
    return response.writeWith(Mono.just(response.bufferFactory().wrap(bytes)));
  }
}
