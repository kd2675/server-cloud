package com.example.cloud.common.supplier;

import com.example.cloud.common.health.act.HealthController;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.client.DefaultServiceInstance;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.data.redis.core.ReactiveValueOperations;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class BatchWorkerHealthTest {
    @Test
    @SuppressWarnings("unchecked")
    void usesOnlyProbedWorkersWhenRedisIsDownAndSwitchesToAConfirmedBackup() {
        DiscoveryClient discovery = mock(DiscoveryClient.class);
        ReactiveRedisTemplate<String, Object> redis = mock(ReactiveRedisTemplate.class);
        ReactiveValueOperations<String, Object> values = mock(ReactiveValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenReturn(Mono.error(new IllegalStateException("Redis unavailable")));
        when(discovery.getInstances("service-batch")).thenReturn(List.of(
                instance("one", "service-batch", 10180), instance("two", "service-batch", 10181)));
        when(discovery.getInstances("service-batch-backup")).thenReturn(List.of(instance("backup", "service-batch-backup", 10182)));

        Set<Integer> healthy = new java.util.HashSet<>(Set.of(10180, 10182));
        WebClient client = WebClient.builder().exchangeFunction(request -> {
            HttpStatus status = healthy.contains(request.url().getPort()) ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE;
            return Mono.just(ClientResponse.create(status).body("{}").build());
        }).build();
        var supplier = new EurekaWeightedBasedRedisInstanceSupplier(discovery, redis, client);
        HealthController health = new HealthController(supplier);

        assertThat(routedIds(supplier)).isEmpty();
        assertThat(health.batchReadiness().block(Duration.ofSeconds(2)).getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        supplier.pollHealth().block(Duration.ofSeconds(2));
        assertThat(routedIds(supplier)).containsExactly("one");
        assertThat(health.batchReadiness().block(Duration.ofSeconds(2)).getStatusCode()).isEqualTo(HttpStatus.OK);

        healthy.remove(10180);
        supplier.pollHealth().block(Duration.ofSeconds(2));
        assertThat(routedIds(supplier)).containsExactly("backup");
    }

    private Set<String> routedIds(EurekaWeightedBasedRedisInstanceSupplier supplier) {
        return supplier.get().blockFirst(Duration.ofSeconds(2)).stream()
                .map(ServiceInstance::getInstanceId).collect(Collectors.toSet());
    }

    private ServiceInstance instance(String id, String service, int port) {
        return new DefaultServiceInstance(id, service, "127.0.0.1", port, false);
    }
}
