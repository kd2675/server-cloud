package com.example.cloud.common.supplier;

import com.example.cloud.common.config.filter.BatchWorkerFailoverFilter;
import com.example.cloud.common.exception.GlobalErrorWebExceptionHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.web.reactive.error.DefaultErrorAttributes;
import org.springframework.cloud.client.DefaultServiceInstance;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.cloud.client.loadbalancer.DefaultResponse;
import org.springframework.cloud.client.loadbalancer.EmptyResponse;
import org.springframework.cloud.client.loadbalancer.LoadBalancerProperties;
import org.springframework.cloud.gateway.config.GatewayLoadBalancerProperties;
import org.springframework.cloud.gateway.config.HttpClientProperties;
import org.springframework.cloud.gateway.filter.NettyRoutingFilter;
import org.springframework.cloud.gateway.filter.NettyWriteResponseFilter;
import org.springframework.cloud.gateway.filter.OrderedGatewayFilter;
import org.springframework.cloud.gateway.filter.ReactiveLoadBalancerClientFilter;
import org.springframework.cloud.gateway.filter.RouteToRequestUrlFilter;
import org.springframework.cloud.gateway.filter.factory.RetryGatewayFilterFactory;
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter;
import org.springframework.cloud.gateway.handler.FilteringWebHandler;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.loadbalancer.core.ReactorServiceInstanceLoadBalancer;
import org.springframework.cloud.loadbalancer.support.LoadBalancerClientFactory;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.netty.Connection;
import reactor.netty.DisposableServer;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.server.HttpServer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR;

class BatchWorkerFailoverIntegrationTest {
    private static final String PRIMARY = "service-batch";
    private static final String BACKUP = "service-batch-backup";
    private static final String PATH = "/service/batch/api/gateway/executeAsync";

    private final List<DisposableServer> servers = new ArrayList<>();
    private final StaticApplicationContext context = new StaticApplicationContext();

    @AfterEach
    void stopServers() {
        servers.forEach(DisposableServer::disposeNow);
        context.close();
    }

    @Test
    void refusedConnectionSendsThePostBodyOnceToTheNextWorker() throws Exception {
        Worker stopping = worker("stopping", PRIMARY, 200, false);
        Worker available = worker("available", PRIMARY, 200, false);
        WebTestClient gateway = gateway(List.of(stopping, available), List.of(), false);

        stopping.server().disposeNow();

        gateway.post().uri(PATH).bodyValue("scheduled request").exchange()
                .expectStatus().isOk().expectBody(String.class).isEqualTo("available");
        assertThat(stopping.requests()).isEmpty();
        assertThat(available.requests()).containsExactly("scheduled request");
    }

    @Test
    void twoRefusedConnectionsUseTheConfirmedBackup() throws Exception {
        Worker first = worker("first", PRIMARY, 200, false);
        Worker second = worker("second", PRIMARY, 200, false);
        Worker backup = worker("backup", BACKUP, 200, false);
        WebTestClient gateway = gateway(List.of(first, second), List.of(backup), false);

        first.server().disposeNow();
        second.server().disposeNow();

        gateway.post().uri(PATH).bodyValue("scheduled request").exchange()
                .expectStatus().isOk().expectBody(String.class).isEqualTo("backup");
        assertThat(backup.requests()).containsExactly("scheduled request");
    }

    @Test
    void returns503WhenNoWorkerCanBeReached() throws Exception {
        Worker first = worker("first", PRIMARY, 200, false);
        Worker second = worker("second", PRIMARY, 200, false);
        WebTestClient gateway = gateway(List.of(first, second), List.of(), false);

        first.server().disposeNow();
        second.server().disposeNow();

        gateway.post().uri(PATH).bodyValue("scheduled request").exchange()
                .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
                .expectBody().jsonPath("$.success").isEqualTo(false);
    }

    @Test
    void aWorkerThatClosesAfterReceivingTheBodyDoesNotCauseAWriteReplay() throws Exception {
        Worker disconnected = worker("disconnected", PRIMARY, 200, true);
        Worker available = worker("available", PRIMARY, 200, false);
        WebTestClient gateway = gateway(List.of(disconnected, available), List.of(), false);

        gateway.post().uri(PATH).bodyValue("scheduled request").exchange()
                .expectStatus().is5xxServerError();
        assertThat(disconnected.requests()).containsExactly("scheduled request");
        assertThat(available.requests()).isEmpty();
    }

    @Test
    void anUpstreamErrorStatusDoesNotCauseAWriteReplay() throws Exception {
        Worker unavailable = worker("unavailable", PRIMARY, 503, false);
        Worker available = worker("available", PRIMARY, 200, false);
        WebTestClient gateway = gateway(List.of(unavailable, available), List.of(), false);

        gateway.post().uri(PATH).bodyValue("scheduled request").exchange()
                .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(unavailable.requests()).containsExactly("scheduled request");
        assertThat(available.requests()).isEmpty();
    }

    @Test
    void readRetrySelectsAnotherWorkerWithoutTakingTheFirstOutOfService() throws Exception {
        Worker unavailable = worker("unavailable", PRIMARY, 503, false);
        Worker available = worker("available", PRIMARY, 200, false);
        WebTestClient gateway = gateway(List.of(unavailable, available), List.of(), true);

        for (int call = 0; call < 2; call++) {
            gateway.get().uri("/service/batch/metrics/system-info").exchange()
                    .expectStatus().isOk().expectBody(String.class).isEqualTo("available");
        }
        assertThat(unavailable.requests()).hasSize(2);
        assertThat(available.requests()).hasSize(2);
    }

    @SuppressWarnings("unchecked")
    private WebTestClient gateway(List<Worker> primary, List<Worker> backup, boolean read) throws Exception {
        DiscoveryClient discovery = mock(DiscoveryClient.class);
        when(discovery.getInstances(PRIMARY)).thenReturn(primary.stream().map(Worker::instance).toList());
        when(discovery.getInstances(BACKUP)).thenReturn(backup.stream().map(Worker::instance).toList());
        var supplier = new EurekaWeightedBasedRedisInstanceSupplier(discovery, null, WebClient.create());
        supplier.pollHealth().block(Duration.ofSeconds(5));

        LoadBalancerClientFactory factory = mock(LoadBalancerClientFactory.class);
        ReactorServiceInstanceLoadBalancer selectFirst = request -> supplier.get(request).next().map(instances ->
                instances.isEmpty() ? new EmptyResponse() : new DefaultResponse(instances.getFirst()));
        when(factory.getInstance(PRIMARY, ReactorServiceInstanceLoadBalancer.class)).thenReturn(selectFirst);
        when(factory.getProperties(PRIMARY)).thenReturn(new LoadBalancerProperties());

        ObjectProvider<List<HttpHeadersFilter>> headers = mock(ObjectProvider.class);
        when(headers.getIfAvailable()).thenReturn(List.of());
        var handler = new FilteringWebHandler(List.of(new NettyWriteResponseFilter(List.of()),
                new BatchWorkerFailoverFilter(supplier), new RouteToRequestUrlFilter(),
                new ReactiveLoadBalancerClientFilter(factory, new GatewayLoadBalancerProperties()),
                new NettyRoutingFilter(HttpClient.create(), headers, new HttpClientProperties())));
        var route = Route.async().id(read ? BatchWorkerFailoverFilter.READ_ROUTE_ID : "service-batch-write-no-fallback")
                .uri("lb://service-batch").predicate(exchange -> true);
        if (read) {
            route.filter(new OrderedGatewayFilter(
                    new RetryGatewayFilterFactory().apply(new RetryGatewayFilterFactory.RetryConfig()
                            .setMethods(HttpMethod.GET).setSeries(HttpStatus.Series.SERVER_ERROR).setRetries(2)), 0));
        }
        Route targetRoute = route.build();
        var errors = new GlobalErrorWebExceptionHandler(new DefaultErrorAttributes(), context, ServerCodecConfigurer.create());
        errors.afterPropertiesSet();
        return WebTestClient.bindToWebHandler(exchange -> {
            exchange.getAttributes().put(GATEWAY_ROUTE_ATTR, targetRoute);
            return handler.handle(exchange).onErrorResume(error -> errors.handle(exchange, error));
        }).build();
    }

    private Worker worker(String id, String serviceId, int status, boolean disconnect) {
        List<String> requests = new CopyOnWriteArrayList<>();
        DisposableServer server = HttpServer.create().host("127.0.0.1").port(0)
                .handle((request, response) -> {
                    if (request.uri().equals("/actuator/health") || request.uri().equals("/service/batch/metrics/load")) {
                        return response.header("Content-Type", "application/json").sendString(Mono.just("{}"));
                    }
                    return request.receive().aggregate().asString().defaultIfEmpty("").flatMap(body -> {
                        requests.add(body);
                        if (disconnect) {
                            response.withConnection(Connection::dispose);
                            return Mono.empty();
                        }
                        return response.status(status).sendString(Mono.just(id)).then();
                    });
                }).bindNow(Duration.ofSeconds(5));
        servers.add(server);
        return new Worker(server, new DefaultServiceInstance(id, serviceId, "127.0.0.1", server.port(), false), requests);
    }

    private record Worker(DisposableServer server, ServiceInstance instance, List<String> requests) {}
}
