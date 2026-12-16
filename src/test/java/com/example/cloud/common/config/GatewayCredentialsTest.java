package com.example.cloud.common.config;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;

class GatewayCredentialsTest {
    @Test
    void acceptsOnlyTheConfiguredGatewayValue() {
        var config = new CloudConfig(null, null, null, null);
        ReflectionTestUtils.setField(config, "gatewayHeader", "test-gateway");
        for (String value : new String[]{"test-gateway", "test-worker", ""}) {
            var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/service/batch/test")
                    .header("Auth-header", value).build());
            config.gatewayAuthFilter().filter(exchange, request -> {
                request.getResponse().setStatusCode(HttpStatus.OK);
                return Mono.empty();
            }).block();
            assertThat(exchange.getResponse().getStatusCode()).isEqualTo(
                    value.equals("test-gateway") ? HttpStatus.OK : HttpStatus.UNAUTHORIZED);
        }
    }
}
