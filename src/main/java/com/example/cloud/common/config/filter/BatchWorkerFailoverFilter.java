package com.example.cloud.common.config.filter;

import com.example.cloud.common.supplier.EurekaWeightedBasedRedisInstanceSupplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.loadbalancer.Response;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.filter.RouteToRequestUrlFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.NotFoundException;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.Exceptions;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.ConnectException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.CLIENT_RESPONSE_ATTR;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_LOADBALANCER_RESPONSE_ATTR;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR;

@Slf4j
@Component
@RequiredArgsConstructor
public class BatchWorkerFailoverFilter implements GlobalFilter, Ordered {
    public static final String READ_ROUTE_ID = "service-batch-loadbalanced";
    private static final int MAX_CONNECTION_RETRIES = 2;

    private final EurekaWeightedBasedRedisInstanceSupplier workers;

    @Override
    public int getOrder() {
        // Retry from before RouteToRequestUrlFilter so that the next attempt runs load balancing again.
        return RouteToRequestUrlFilter.ROUTE_TO_URL_FILTER_ORDER - 1;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        Route route = exchange.getAttribute(GATEWAY_ROUTE_ATTR);
        if (route == null || !"lb".equals(route.getUri().getScheme())
                || !workers.getServiceId().equals(route.getUri().getHost())) {
            return chain.filter(exchange);
        }

        if (HttpMethod.GET.equals(exchange.getRequest().getMethod()) && READ_ROUTE_ID.equals(route.getId())) {
            // Spring Cloud Gateway already retries this read route. Keep failed candidates out of that request.
            return attempt(exchange, chain)
                    .doOnError(error -> excludeSelectedWorker(exchange))
                    .doOnSuccess(ignored -> {
                        HttpStatusCode status = exchange.getResponse().getStatusCode();
                        if (status != null && status.is5xxServerError()) {
                            excludeSelectedWorker(exchange);
                        }
                    });
        }

        AtomicBoolean bodySubscribed = new AtomicBoolean();
        var request = new ServerHttpRequestDecorator(exchange.getRequest()) {
            @Override
            public Flux<DataBuffer> getBody() {
                return Flux.defer(() -> {
                    bodySubscribed.set(true);
                    return super.getBody();
                });
            }
        };
        var tracked = exchange.mutate().request(request).build();
        return routeUnsentRequest(tracked, chain, bodySubscribed, MAX_CONNECTION_RETRIES);
    }

    private Mono<Void> routeUnsentRequest(ServerWebExchange exchange, GatewayFilterChain chain,
                                          AtomicBoolean bodySubscribed, int remainingRetries) {
        return attempt(exchange, chain).onErrorResume(error -> {
            ServiceInstance worker = selectedWorker(exchange);
            if (worker == null || !connectionFailed(error) || bodySubscribed.get()
                    || exchange.getResponse().isCommitted() || exchange.getAttribute(CLIENT_RESPONSE_ATTR) != null) {
                return Mono.error(error);
            }
            if (remainingRetries == 0) {
                return Mono.error(NotFoundException.create(false, "No reachable batch worker", error));
            }
            log.info("Selecting another batch worker after connection failure: requestId={}, worker={}",
                    exchange.getRequest().getId(), worker.getInstanceId());
            ServerWebExchangeUtils.reset(exchange);
            return routeUnsentRequest(exchange, chain, bodySubscribed, remainingRetries - 1);
        });
    }

    private Mono<Void> attempt(ServerWebExchange exchange, GatewayFilterChain chain) {
        exchange.getAttributes().remove(GATEWAY_LOADBALANCER_RESPONSE_ATTR);
        exchange.getAttributes().remove(CLIENT_RESPONSE_ATTR);
        return Mono.defer(() -> chain.filter(exchange))
                .doOnError(error -> {
                    ServiceInstance worker = selectedWorker(exchange);
                    if (worker != null && connectionFailed(error) && exchange.getAttribute(CLIENT_RESPONSE_ATTR) == null) {
                        workers.recordConnectionFailure(worker);
                        excludeSelectedWorker(exchange);
                    }
                });
    }

    private static boolean connectionFailed(Throwable error) {
        Throwable cause = Exceptions.unwrap(error);
        return cause instanceof ConnectException || cause.getCause() instanceof ConnectException;
    }

    private static ServiceInstance selectedWorker(ServerWebExchange exchange) {
        Response<?> selected = exchange.getAttribute(GATEWAY_LOADBALANCER_RESPONSE_ATTR);
        return selected != null && selected.getServer() instanceof ServiceInstance worker ? worker : null;
    }

    private static void excludeSelectedWorker(ServerWebExchange exchange) {
        ServiceInstance worker = selectedWorker(exchange);
        if (worker != null) {
            Set<String> excluded = exchange.getAttribute(EurekaWeightedBasedRedisInstanceSupplier.EXCLUDED_WORKERS_ATTR);
            if (excluded == null) {
                excluded = new HashSet<>();
                exchange.getAttributes().put(EurekaWeightedBasedRedisInstanceSupplier.EXCLUDED_WORKERS_ATTR, excluded);
            }
            excluded.add(worker.getInstanceId());
        }
    }
}
