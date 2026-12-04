package com.example.cloud.common.config.filter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR;

class GatewayLoggingFilterTest {

    @Test
    void recordsRouteAndStatusWithoutLoggingRequestHeadersOrQuery() {
        var request = MockServerHttpRequest.get("/batch/search?query=private-query")
                .header("Authorization", "Bearer private-token")
                .header("Cookie", "session=private-cookie")
                .build();
        var exchange = MockServerWebExchange.from(request);
        var route = Route.async().id("batch-search").uri("http://batch").predicate(current -> true).build();
        exchange.getAttributes().put(GATEWAY_ROUTE_ATTR, route);

        var prefilter = new PreLoggingFilter().apply(new PreLoggingFilter.Config());
        var postfilter = new PostLoggingFilter().apply(new PostLoggingFilter.Config());
        Logger preLogger = (Logger) LoggerFactory.getLogger(PreLoggingFilter.class);
        Logger postLogger = (Logger) LoggerFactory.getLogger(PostLoggingFilter.class);
        Level previousLevel = preLogger.getLevel();
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        preLogger.addAppender(events);
        postLogger.addAppender(events);
        preLogger.setLevel(Level.DEBUG);
        try {
            prefilter.filter(exchange, incoming -> {
                assertThat(incoming).isSameAs(exchange);
                assertThat(incoming.getRequest().getHeaders().getFirst("Authorization")).isEqualTo("Bearer private-token");
                return postfilter.filter(incoming, downstream -> {
                    downstream.getResponse().setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
                    return Mono.empty();
                });
            }).block();
        } finally {
            preLogger.setLevel(previousLevel);
            preLogger.detachAppender(events);
            postLogger.detachAppender(events);
            events.stop();
        }

        assertThat(events.list).extracting(ILoggingEvent::getLevel).containsExactly(Level.DEBUG, Level.WARN);
        assertThat(events.list).extracting(ILoggingEvent::getFormattedMessage)
                .allSatisfy(message -> assertThat(message)
                        .contains("route=batch-search", "requestId=" + request.getId())
                        .doesNotContain("private-token", "private-cookie", "private-query"))
                .last().asString().contains("status=503");
    }

    @Test
    void recordsExceptionTypeAndPreservesTheOriginalFailure() {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/batch/search").build());
        var failure = new IllegalStateException("private-upstream-response");
        Logger logger = (Logger) LoggerFactory.getLogger(PostLoggingFilter.class);
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try {
            var filter = new PostLoggingFilter().apply(new PostLoggingFilter.Config());
            assertThatThrownBy(() -> filter.filter(exchange, incoming -> Mono.error(failure)).block())
                    .isSameAs(failure);
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
        assertThat(events.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getFormattedMessage())
                    .contains("errorType=IllegalStateException", "requestId=" + exchange.getRequest().getId())
                    .doesNotContain("private-upstream-response");
            assertThat(event.getThrowableProxy()).isNull();
        });
    }
}
