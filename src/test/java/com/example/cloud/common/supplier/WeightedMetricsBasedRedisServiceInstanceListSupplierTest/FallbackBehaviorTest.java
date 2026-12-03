package com.example.cloud.common.supplier.WeightedMetricsBasedRedisServiceInstanceListSupplierTest;

import com.example.cloud.common.supplier.EurekaWeightedBasedRedisInstanceSupplier;
import com.example.cloud.common.supplier.ExtendedServiceInstanceListSupplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.client.ServiceInstance;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

@DisplayName("Fallback 동작 테스트")
class FallbackBehaviorTest extends WeightedMetricsTestBase {

    @Test
    void doesNotRouteToUnverifiedInstancesIfRedisIsUnreachable() {
        when(reactiveValueOperations.get(anyString()))
                .thenReturn(Mono.error(new RuntimeException("Redis connection timeout")));

        StepVerifier.create(supplier.get()).expectNext(List.of()).verifyComplete();
    }

    @Test
    void doesNotRouteToUnverifiedInstancesWithoutRedis() {
        ExtendedServiceInstanceListSupplier noRedis =
                new EurekaWeightedBasedRedisInstanceSupplier(context, discoveryClient, null);

        StepVerifier.create(noRedis.get()).expectNext(List.of()).verifyComplete();
    }

    @Test
    @DisplayName("건강하지 않은 primary 인스턴스들 - backup Fallback 동작")
    void testGetWithUnhealthyInstancesFallback() {
        // Given - 모든 인스턴스가 건강하지 않음
        Map<String, Object> unhealthyData = createHealthData(false);

        when(reactiveValueOperations.get(anyString()))
                .thenReturn(Mono.just(unhealthyData));
        when(reactiveValueOperations.get("loadbalancer:health:service-batch-backup-1"))
                .thenReturn(Mono.just(createHealthData(true)));

        // When
        Flux<List<ServiceInstance>> result = supplier.get();

        // Then - 건강한 primary 인스턴스 없음 -> service-batch-backup 조회
        StepVerifier.create(result)
                .expectNextMatches(instances -> {
                    assertThat(instances).hasSize(1);
                    ServiceInstance backup = instances.get(0);
                    assertThat(backup.getServiceId()).isEqualTo("service-batch-backup");
                    assertThat(backup.getInstanceId()).isEqualTo("service-batch-backup-1");
                    assertThat(backup.getPort()).isEqualTo(8084);
                    return true;
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("backup 인스턴스는 supplier 생성 이후 Eureka 변경을 반영한다")
    void testBackupInstancesAreResolvedDynamically() {
        // Given - supplier 생성 이후 backup 인스턴스가 바뀌는 상황
        Map<String, Object> unhealthyData = createHealthData(false);

        when(reactiveValueOperations.get(anyString()))
                .thenReturn(Mono.just(unhealthyData));
        when(reactiveValueOperations.get("loadbalancer:health:service-batch-backup-new"))
                .thenReturn(Mono.just(createHealthData(true)));
        when(discoveryClient.getInstances("service-batch-backup"))
                .thenReturn(List.of(createInstance("service-batch-backup", "service-batch-backup-new", "localhost", 8090)));

        // When
        Flux<List<ServiceInstance>> result = supplier.get();

        // Then
        StepVerifier.create(result)
                .expectNextMatches(instances -> {
                    assertThat(instances).hasSize(1);
                    ServiceInstance backup = instances.get(0);
                    assertThat(backup.getServiceId()).isEqualTo("service-batch-backup");
                    assertThat(backup.getInstanceId()).isEqualTo("service-batch-backup-new");
                    assertThat(backup.getPort()).isEqualTo(8090);
                    return true;
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("Redis 부분적 실패 시 동작")
    void testGetWithPartialRedisFailure() {
        // Given - 정확한 Redis 키로 Mock 설정
        Map<String, Object> healthyData = createHealthData(true);
        Map<String, Object> metricsData = createMetricsData(30.0, 40.0, 50.0);
        
        when(reactiveValueOperations.get("loadbalancer:health:service-batch-1"))
                .thenReturn(Mono.just(healthyData));
        when(reactiveValueOperations.get("loadbalancer:metrics:service-batch-1"))
                .thenReturn(Mono.just(metricsData));
        
        // 나머지는 건강하지 않음
        Map<String, Object> unhealthyData = createHealthData(false);
        when(reactiveValueOperations.get("loadbalancer:health:service-batch-2"))
                .thenReturn(Mono.just(unhealthyData));
        when(reactiveValueOperations.get("loadbalancer:health:service-batch-3"))
                .thenReturn(Mono.just(unhealthyData));

        // When
        Flux<List<ServiceInstance>> result = supplier.get();

        // Then
        StepVerifier.create(result)
                .expectNextMatches(instances -> {
                    assertThat(instances).isNotEmpty();
                    
                    // service-batch-1만 건강하므로 이것만 포함
                    boolean hasBatch1 = instances.stream()
                            .anyMatch(inst -> "service-batch-1".equals(inst.getInstanceId()));
                    assertThat(hasBatch1).isTrue();
                    
                    // 가중치 계산: 30.0 -> 100.0/30.0 = 3.33 -> 3개
                    long batch1Count = instances.stream()
                            .filter(inst -> "service-batch-1".equals(inst.getInstanceId()))
                            .count();
                    assertThat(batch1Count).isEqualTo(3);
                    
                    return true;
                })
                .verifyComplete();
    }

    @Test
    void doesNotSelectABackupKnownToBeDown() {
        when(reactiveValueOperations.get(anyString()))
                .thenReturn(Mono.just(createHealthData(false)));

        StepVerifier.create(supplier.get()).expectNext(List.of()).verifyComplete();
    }
}
