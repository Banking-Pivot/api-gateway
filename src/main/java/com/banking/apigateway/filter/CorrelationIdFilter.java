package com.banking.apigateway.filter;

import io.micrometer.context.ContextRegistry;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * Gives every request that enters the system its correlation identifier: the one the caller sent in
 * {@code X-Correlation-ID} or a new one. The gateway forwards it to the service in the same header,
 * returns it to the caller and writes it in its own log lines, so one request can be followed
 * through the gateway and every service it reached.
 *
 * <p>A request hops between threads, so the identifier travels in the Reactor Context and Reactor
 * copies it to the MDC of whichever thread runs each step ({@code
 * spring.reactor.context-propagation=auto}).
 */
@Component
public class CorrelationIdFilter implements WebFilter, Ordered {

  /** Header that carries the identifier between the caller, the gateway and the services. */
  public static final String HEADER = "X-Correlation-ID";

  /** Name of the identifier in the logs (MDC) and in the Reactor Context. */
  public static final String KEY = "corrId";

  private static final Logger LOG = LoggerFactory.getLogger(CorrelationIdFilter.class);
  private static final Pattern USABLE = Pattern.compile("[A-Za-z0-9._-]{1,64}");

  static {
    ContextRegistry.getInstance()
        .registerThreadLocalAccessor(
            KEY, () -> MDC.get(KEY), id -> MDC.put(KEY, id), () -> MDC.remove(KEY));
  }

  /**
   * Resolves the identifier, sends it on to the service and back to the caller, and logs one line
   * when the request ends.
   *
   * @param exchange the current request and response
   * @param chain the rest of the filters, routing included
   * @return completion of the request
   */
  @Override
  public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
    String id = accept(exchange.getRequest().getHeaders().getFirst(HEADER));
    ServerWebExchange correlated =
        exchange.mutate().request(request -> request.header(HEADER, id)).build();
    ServerHttpResponse response = correlated.getResponse();
    // On commit, so the header of the service's answer is replaced instead of repeated.
    response.beforeCommit(
        () -> {
          response.getHeaders().set(HEADER, id);
          return Mono.empty();
        });
    long startedAt = System.nanoTime();
    return chain
        .filter(correlated)
        .doOnSuccess(done -> logRequest(correlated, id, startedAt, null))
        .doOnError(failure -> logRequest(correlated, id, startedAt, failure))
        .contextWrite(context -> context.put(KEY, id));
  }

  /** Before every other filter, so all of them log with the identifier. */
  @Override
  public int getOrder() {
    return Ordered.HIGHEST_PRECEDENCE;
  }

  // The received value when it is short and cannot break a log line; otherwise a new one.
  private static String accept(String received) {
    return received != null && USABLE.matcher(received).matches()
        ? received
        : UUID.randomUUID().toString();
  }

  // Method, path and outcome only: the query string, headers and body can carry personal data.
  private static void logRequest(
      ServerWebExchange exchange, String id, long startedAt, Throwable failure) {
    if (LOG.isInfoEnabled()) {
      try (MDC.MDCCloseable ignored = MDC.putCloseable(KEY, id)) {
        LOG.info(
            "{} {} -> {} in {} ms",
            exchange.getRequest().getMethod(),
            exchange.getRequest().getPath().value(),
            outcome(exchange.getResponse().getStatusCode(), failure),
            (System.nanoTime() - startedAt) / 1_000_000);
      }
    }
  }

  private static Object outcome(HttpStatusCode status, Throwable failure) {
    if (failure != null) {
      return "failed with " + failure.getClass().getSimpleName();
    }
    return status == null ? "no status" : status.value();
  }
}
