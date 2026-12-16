package com.example.cloud.common.config.filter;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilter;
import org.springframework.cloud.gateway.filter.factory.AbstractGatewayFilterFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class HeaderFilter extends AbstractGatewayFilterFactory<HeaderFilter.Config> {

    @Value("${CLOUD_AUTH_HEADER_VALUE}")
    private String gatewayHeader;

    @Override
    public GatewayFilter apply(HeaderFilter.Config config) {
        return (exchange, chain) -> {
            ServerHttpRequest request = exchange.getRequest();

            String authorizationHeader = request.getHeaders().getFirst("Auth-header");
            if (authorizationHeader == null) {
                return OnError.onError(exchange, "No Header", HttpStatus.UNAUTHORIZED);
            }

            if (gatewayHeader.isBlank() || !gatewayHeader.equals(authorizationHeader)) {
                return OnError.onError(exchange, "Not Match Header", HttpStatus.UNAUTHORIZED);
            }

            return chain.filter(exchange);
        };
    }

    @Getter
    @Setter
    public static class Config {}

}
