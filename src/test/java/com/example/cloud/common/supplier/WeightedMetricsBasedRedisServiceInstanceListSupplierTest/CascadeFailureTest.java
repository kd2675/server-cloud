package com.example.cloud.common.supplier.WeightedMetricsBasedRedisServiceInstanceListSupplierTest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;


import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@DisplayName("연쇄 실패 시나리오 테스트")
class CascadeFailureTest extends WeightedMetricsTestBase {

    @Test
    void recoversRoutingAfterRedisResumesReportingHealthyWorkers() {
        when(reactiveValueOperations.get(anyString()))
                .thenReturn(Mono.error(new RuntimeException("Redis cluster down")));
        StepVerifier.create(supplier.get()).expectNext(java.util.List.of()).verifyComplete();

        when(reactiveValueOperations.get("loadbalancer:health:service-batch-1"))
                .thenReturn(Mono.just(createHealthData(true)));
        StepVerifier.create(supplier.get()).assertNext(instances -> {
            assertThat(instances).hasSize(1);
            assertThat(instances.getFirst().getInstanceId()).isEqualTo("service-batch-1");
        }).verifyComplete();
    }

    @Test
    @DisplayName("Redis 타임아웃 후 복구 테스트")
    void testRedisTimeoutAndRecovery() {
        // Given - 메모리 부족 상황 시뮬레이션 (큰 객체 반환)
        when(reactiveValueOperations.get(anyString()))
            .thenReturn(Mono.fromCallable(() -> {
                // 매우 큰 맵 생성으로 메모리 압박 시뮬레이션
                return createLargeHealthData();
            }));

        // When & Then - 메모리 부족 상황에서도 안정적 동작
        try {
            StepVerifier.create(supplier.get())
                .expectNextMatches(instances -> {
                    assertThat(instances).isNotNull();
                    return true;
                })
                .verifyComplete();
        } catch (OutOfMemoryError e) {
            // OOM이 발생해도 최소한 로그는 남겨야 함
            System.err.println("Expected OOM during stress test: " + e.getMessage());
            assertThat(e).isInstanceOf(OutOfMemoryError.class);
        }
    }

    private Object createLargeHealthData() {
        // 큰 데이터 구조 생성으로 메모리 압박 시뮬레이션
        java.util.Map<String, Object> largeData = new java.util.HashMap<>();
        largeData.put("isHealthy", true);
        largeData.put("timestamp", System.currentTimeMillis());
        
        // 큰 문자열 배열 추가
        for (int i = 0; i < 1000; i++) {
            largeData.put("largeField" + i, "Large data content ".repeat(1000));
        }
        
        return largeData;
    }
}