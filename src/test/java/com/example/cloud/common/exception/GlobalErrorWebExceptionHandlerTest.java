package com.example.cloud.common.exception;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.web.reactive.error.DefaultErrorAttributes;
import org.springframework.cloud.gateway.support.NotFoundException;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class GlobalErrorWebExceptionHandlerTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void returnsServiceUnavailableWhenGatewayHasNoUpstreamInstance(boolean use404) throws Exception {
        try (var context = new StaticApplicationContext()) {
            var handler = new GlobalErrorWebExceptionHandler(new DefaultErrorAttributes(), context, ServerCodecConfigurer.create());
            handler.afterPropertiesSet();
            var exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/batch/executeAsync").build());

            handler.handle(exchange, NotFoundException.create(use404, "Unable to find instance"))
                    .block(Duration.ofSeconds(2));

            assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(exchange.getResponse().getBodyAsString().block(Duration.ofSeconds(2)))
                    .contains("\"success\":false", "\"code\":503");
        }
    }
}
