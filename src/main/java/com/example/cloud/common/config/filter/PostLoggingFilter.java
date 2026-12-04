package com.example.cloud.common.config.filter;

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.filter.GatewayFilter;
import org.springframework.cloud.gateway.filter.factory.AbstractGatewayFilterFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;

import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR;

@Slf4j
@Component
public class PostLoggingFilter extends AbstractGatewayFilterFactory<PostLoggingFilter.Config> {

    public PostLoggingFilter() {
        super(Config.class);
    }

    @Override
    public GatewayFilter apply(Config config) {
        return (exchange, chain) -> {
            String requestId = exchange.getRequest().getId();
            Route route = exchange.getAttribute(GATEWAY_ROUTE_ATTR);
            String routeId = route == null ? "-" : route.getId();
            return chain.filter(exchange)
                    .doOnSuccess(ignored -> {
                        HttpStatusCode status = exchange.getResponse().getStatusCode();
                        if (status != null && status.is5xxServerError()) {
                            log.warn("Gateway response: requestId={}, route={}, status={}", requestId, routeId, status.value());
                        } else {
                            log.info("Gateway response: requestId={}, route={}, status={}",
                                    requestId, routeId, status == null ? 200 : status.value());
                        }
                    })
                    .doOnError(failure -> log.warn("Gateway request failed: requestId={}, route={}, errorType={}",
                            requestId, routeId, failure.getClass().getSimpleName()));
        };
    }

    @Getter
    @Setter
    public static class Config {
    }

}
