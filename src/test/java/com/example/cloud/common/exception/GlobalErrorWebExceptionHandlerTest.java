package com.example.cloud.common.exception;

import org.junit.jupiter.api.Test;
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
    @Test
    void preservesServiceUnavailableWhenGatewayHasNoUpstreamInstance() throws Exception {
        try (var context = new StaticApplicationContext()) {
            var handler = new GlobalErrorWebExceptionHandler(new DefaultErrorAttributes(), context, ServerCodecConfigurer.create());
            handler.afterPropertiesSet();
            var exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/batch/executeAsync").build());

            handler.handle(exchange, NotFoundException.create(false, "Unable to find instance"))
                    .block(Duration.ofSeconds(2));

            assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(exchange.getResponse().getBodyAsString().block(Duration.ofSeconds(2)))
                    .contains("\"success\":false", "\"code\":503");
        }
    }
}
