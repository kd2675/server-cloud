package com.example.cloud.common.supplier;

import com.example.cloud.common.instance.LoadBalancedServiceBatchInstance;
import com.example.cloud.common.instance.WeightedInstance;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.cloud.client.loadbalancer.Request;
import org.springframework.cloud.client.loadbalancer.RequestDataContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

@Slf4j
@Service
public class EurekaWeightedBasedRedisInstanceSupplier implements ExtendedServiceInstanceListSupplier {
    public static final String EXCLUDED_WORKERS_ATTR = EurekaWeightedBasedRedisInstanceSupplier.class.getName() + ".excludedWorkers";
    private final String serviceId = "service-batch";
    private final String serviceBackupId = "service-batch-backup";

    private final WebClient webClient;

    // 유레카 인스턴스
    private final DiscoveryClient discoveryClient;

    // Redis 캐시 사용
    private final ReactiveRedisTemplate<String, Object> reactiveRedisTemplate;
    private static final long CACHE_TTL_SECONDS = 30;
    private static final Duration REDIS_TIMEOUT = Duration.ofMillis(500);
    private final Map<String, HealthSample> localHealth = new ConcurrentHashMap<>();
    private Disposable monitoring;

    // Redis 키 패턴
    private static final String METRICS_KEY_PREFIX = "loadbalancer:metrics:";
    private static final String HEALTH_KEY_PREFIX = "loadbalancer:health:";

    // 가중치
    private static final double MIN_WEIGHT = 1.0;
    private static final double MAX_WEIGHT = 10.0;
    private static final String LOAD_BALANCING_STRATEGY = "WEIGHTED"; // WEIGHTED, BEST_ONLY, THRESHOLD

    @Autowired
    public EurekaWeightedBasedRedisInstanceSupplier(
            ConfigurableApplicationContext context,
            DiscoveryClient discoveryClient,
            @Autowired(required = false) ReactiveRedisTemplate<String, Object> reactiveRedisTemplate) {
        this(discoveryClient, reactiveRedisTemplate, WebClient.builder()
                .codecs(configurer -> configurer.defaultCodecs().maxInMemorySize(2 * 1024 * 1024)).build());
    }

    EurekaWeightedBasedRedisInstanceSupplier(DiscoveryClient discoveryClient,
                                             ReactiveRedisTemplate<String, Object> reactiveRedisTemplate,
                                             WebClient webClient) {
        this.discoveryClient = discoveryClient;
        this.reactiveRedisTemplate = reactiveRedisTemplate;
        this.webClient = webClient;

        log.info("EurekaWeightedBasedRedisInstanceSupplier 초기화 완료 (Redis: {}, 전략: {})",
                reactiveRedisTemplate != null,
                LOAD_BALANCING_STRATEGY);

    }

    @Override
    public String getServiceId() {
        return serviceId;
    }

    /**
     * 가중 기반 로드밸런싱 메인 메서드
     */
    @Override
    public Flux<List<ServiceInstance>> get() {
        return candidates(Set.of());
    }

    @Override
    public Flux<List<ServiceInstance>> get(Request request) {
        Object excluded = request.getContext() instanceof RequestDataContext context
                ? context.getClientRequest().getAttributes().get(EXCLUDED_WORKERS_ATTR) : null;
        return candidates(excluded instanceof Set<?> ids ? ids : Set.of());
    }

    private Flux<List<ServiceInstance>> candidates(Set<?> excluded) {
        return getHealthyInstances(serviceId)
                .map(instances -> instances.stream()
                        .filter(instance -> !excluded.contains(instance.getInstanceId()))
                        .toList())
                .flatMap(this::createWeightedInstanceListAsync)
                .onErrorReturn(List.of())
                .flatMap(instances -> instances.isEmpty() ? getFallbackInstances(excluded) : Mono.just(instances))
                .flux();
    }

    public void recordConnectionFailure(ServiceInstance instance) {
        storeLatestHealth(instance.getInstanceId(), new HealthSample(false, System.nanoTime()));
    }

    /**
     * 가중 기반 인스턴스 리스트 생성 (비동기) - 타입 수정
     */
    private Mono<List<ServiceInstance>> createWeightedInstanceListAsync(List<LoadBalancedServiceBatchInstance> healthyInstances) {
        if (healthyInstances.isEmpty()) {
            log.warn("건강한 service-batch 인스턴스가 없습니다. fallback 인스턴스를 반환합니다.");
            return Mono.just(List.of());
        }

        return Flux.fromIterable(healthyInstances)
                .flatMap(instance ->
                        getInstanceLoadScoreAsync(instance)
                                // LoadBalancedServiceBatchInstance를 ServiceInstance로 캐스팅
                                .map(score -> Map.entry((ServiceInstance) instance, score))
                )
                .collectList()
                .map(this::createWeightedInstanceList)
                .doOnError(error -> log.error("가중 기반 인스턴스 선택 실패", error))
                .onErrorReturn(List.of());
    }

    /**
     * 부하점수 기반 가중 리스트 생성 - 제네릭 타입 명시
     */
    private List<ServiceInstance> createWeightedInstanceList(List<Map.Entry<ServiceInstance, Double>> entries) {
        if (entries.isEmpty()) {
            log.warn("entries in null");
            return List.of();
        }

        // 타입 안전한 가중치 계산
        List<WeightedInstance> weightedInstances = entries.stream()
                .map(entry -> {
                    ServiceInstance instance = entry.getKey();
                    double loadScore = entry.getValue();

                    // 가중치 계산: 부하점수가 낮을수록 높은 가중치
                    double weight = calculateWeight(loadScore);

                    return new WeightedInstance(instance, loadScore, weight);
                })
                .sorted(Comparator.comparingDouble(WeightedInstance::loadScore)) // 점수순 정렬
                .collect(Collectors.toList());

        // 가중치에 따른 인스턴스 복제 리스트 생성
        List<ServiceInstance> weightedList = createWeightedList(weightedInstances);

        // 로그 출력
        logWeightedSelection(weightedInstances, weightedList.size());

        return weightedList;
    }

    /**
     * 부하점수를 가중치로 변환 - NaN 안전 처리
     */
    private double calculateWeight(double loadScore) {
        // NaN, 무한대, 음수 값 사전 처리
        if (Double.isNaN(loadScore) || Double.isInfinite(loadScore) || loadScore < 0) {
            return MIN_WEIGHT; // 기본 최소 가중치 반환
        }

        // 기본 역수 방식: 낮은 점수 = 높은 가중치
        double baseWeight = 100.0 / Math.max(loadScore, 10.0);

        // 최소/최대 가중치 제한
        return Math.max(MIN_WEIGHT, Math.min(MAX_WEIGHT, baseWeight));
    }

    /**
     * 가중치 기반 인스턴스 리스트 생성
     */
    private List<ServiceInstance> createWeightedList(List<WeightedInstance> weightedInstances) {
        List<ServiceInstance> result = new ArrayList<>();

        for (WeightedInstance wi : weightedInstances) {
            int copies = (int) Math.round(wi.weight());
            for (int i = 0; i < copies; i++) {
                result.add(wi.instance());
            }
        }

        // 최소 1개는 보장
        if (result.isEmpty() && !weightedInstances.isEmpty()) {
            result.add(weightedInstances.get(0).instance());
        }

        return result;
    }

    /**
     * 가중 선택 결과 로깅 - 포맷팅 수정
     */
    private void logWeightedSelection(List<WeightedInstance> weightedInstances, int totalCopies) {
        String weightInfo = weightedInstances.stream()
                .map(wi -> {
                    int copies = (int) Math.round(wi.weight());
                    double percentage = totalCopies > 0 ? (copies * 100.0) / totalCopies : 0.0;
                    return String.format("%s(점수:%.1f,가중:%.1f,복사:%d,비율:%.1f%%)",
                            wi.instance().getInstanceId(),
                            wi.loadScore(),
                            wi.weight(),
                            copies,
                            percentage);
                })
                .collect(Collectors.joining(" | "));

        log.debug("가중 기반 로드밸런싱: {} | 총 인스턴스: {}", weightInfo, totalCopies);

        // 효율성 평가
        double avgLoadScore = weightedInstances.stream()
                .mapToDouble(wi -> wi.loadScore())
                .average()
                .orElse(100.0);

        String efficiency = avgLoadScore < 30 ? "EXCELLENT" :
                avgLoadScore < 50 ? "GOOD" :
                        avgLoadScore < 70 ? "FAIR" : "POOR";

        // Java 스타일 포맷팅으로 수정
        log.debug("로드밸런싱 효율성: {} (평균점수: {})", efficiency, String.format("%.1f", avgLoadScore));
    }

    /**
     * 비동기로 부하점수 조회 - 매개변수 타입 수정
     */
    private Mono<Double> getInstanceLoadScoreAsync(LoadBalancedServiceBatchInstance instance) {
        if (reactiveRedisTemplate == null) {
            return Mono.just(100.0);
        }

        String key = METRICS_KEY_PREFIX + instance.getInstanceId();

        try {
            var valueOps = reactiveRedisTemplate.opsForValue();
            if (valueOps == null) {
                return Mono.just(100.0);
            }

            Mono<Object> metricsMono = valueOps.get(key);
            if (metricsMono == null) {
                return Mono.just(100.0);
            }

            return metricsMono
                    .cast(Map.class)
                    .timeout(REDIS_TIMEOUT)
                    .map(metrics -> {
                        Object loadScore = metrics.get("loadScore");
                        if (loadScore instanceof Number) {
                            double score = ((Number) loadScore).doubleValue();
                            return score;
                        }
                        log.error("loadScore가 숫자가 아님: {} -> {}", instance.getInstanceId(), loadScore);
                        return 100.0;
                    })
                    .switchIfEmpty(Mono.just(100.0))
                    .doOnNext(tick -> log.debug("부하점수 : {} -> {}", instance.getInstanceId(), tick))
                    .doOnError(error -> log.error("부하점수 조회 실패 ({}): {}", instance.getInstanceId(), error.getMessage()))
                    .onErrorReturn(100.0);
        } catch (Exception e) {
            log.error("부하점수 조회 중 예외 ({}) : {}", instance.getInstanceId(), e.getMessage());
            return Mono.just(100.0);
        }
    }

    /**
     * Fallback 인스턴스는 매번 Eureka에서 다시 조회한다.
     * service-batch-backup이 server-cloud 기동 이후 등록되어도 재시작 없이 반영하기 위해서다.
     */
    private Mono<List<ServiceInstance>> getFallbackInstances(Set<?> excluded) {
        return getHealthyInstances(serviceBackupId).map(instances ->
                instances.stream().filter(instance -> !excluded.contains(instance.getInstanceId()))
                        .map(ServiceInstance.class::cast).toList());
    }

    @PostConstruct
    void startMonitoring() {
        monitoring = Flux.interval(Duration.ZERO, Duration.ofSeconds(15))
                .onBackpressureDrop()
                .concatMap(tick -> pollHealth()
                        .doOnError(error -> log.warn("Batch worker health polling failed", error))
                        .onErrorResume(error -> Mono.empty()), 1)
                .subscribe();
    }

    @PreDestroy
    void stopMonitoring() {
        if (monitoring != null) {
            monitoring.dispose();
        }
    }

    Mono<Void> pollHealth() {
        return Mono.defer(() -> {
            List<LoadBalancedServiceBatchInstance> instances = new ArrayList<>(getDiscoveredInstances(serviceId));
            instances.addAll(getDiscoveredInstances(serviceBackupId));
            Set<String> ids = instances.stream().map(ServiceInstance::getInstanceId).collect(Collectors.toSet());
            localHealth.keySet().retainAll(ids);
            return Flux.fromIterable(instances).flatMap(this::monitorInstance, 8).then();
        });
    }

    private Mono<Void> monitorInstance(LoadBalancedServiceBatchInstance instance) {
        return Mono.defer(() -> {
            long probeStartedAt = System.nanoTime();
            return webClient.get()
                    .uri(instance.getUri() + "/actuator/health")
                    .retrieve()
                    .toBodilessEntity()
                    .timeout(Duration.ofSeconds(5))
                    .map(response -> response.getStatusCode().is2xxSuccessful())
                    .onErrorReturn(false)
                    .flatMap(healthy -> {
                        String id = instance.getInstanceId();
                        HealthSample previous = localHealth.get(id);
                        if (!storeLatestHealth(id, new HealthSample(healthy, probeStartedAt))) {
                            return Mono.empty();
                        }
                        if (previous == null || previous.healthy() != healthy) {
                            log.info("Batch worker health changed: instance={}, healthy={}", id, healthy);
                        }
                        return cacheSafely(() -> saveHealthStatusToRedis(id, healthy))
                                .then(healthy ? collectLoadMetrics(instance) : cacheSafely(() -> removeMetricsFromRedis(id)));
                    });
        });
    }

    private Mono<Void> collectLoadMetrics(LoadBalancedServiceBatchInstance instance) {
        String id = instance.getInstanceId();
        return webClient.get()
                .uri(instance.getUri() + "/service/batch/metrics/load")
                .retrieve()
                .bodyToMono(Map.class)
                .timeout(Duration.ofSeconds(8))
                .flatMap(metrics -> cacheSafely(() -> saveMetricsToRedis(id, metrics)))
                .onErrorResume(error -> cacheSafely(() -> removeMetricsFromRedis(id)));
    }

    private Mono<Void> cacheSafely(java.util.function.Supplier<Mono<Void>> write) {
        return Mono.defer(write).timeout(REDIS_TIMEOUT).onErrorResume(error -> Mono.empty());
    }

    private record HealthSample(boolean healthy, long checkedAt) {}

    private boolean storeLatestHealth(String instanceId, HealthSample sample) {
        // A probe started before a connection failure can complete after it with an older result.
        return localHealth.merge(instanceId, sample,
                (previous, incoming) -> incoming.checkedAt() - previous.checkedAt() >= 0 ? incoming : previous) == sample;
    }

    /**
     * Redis에 헬스 상태 저장 (타입 안전한 방식)
     */
    private Mono<Void> saveHealthStatusToRedis(String instanceId, boolean isHealthy) {
        if (reactiveRedisTemplate == null) return Mono.empty();

        String key = HEALTH_KEY_PREFIX + instanceId;

        Map<String, Object> healthData = new HashMap<>();
        healthData.put("isHealthy", isHealthy);
        healthData.put("timestamp", System.currentTimeMillis());

        return reactiveRedisTemplate.opsForValue()
                .set(key, healthData, Duration.ofSeconds(CACHE_TTL_SECONDS))
                .doOnSuccess(v -> log.info("헬스 상태 Redis 저장 성공: {} -> {}", instanceId, isHealthy))
                .doOnError(e -> log.error("헬스 상태 Redis 저장 실패: {} -> {}", instanceId, e.getMessage()))
                .then();
    }

    /**
     * Redis에 메트릭 저장 (타입 안전한 방식)
     */
    private Mono<Void> saveMetricsToRedis(String instanceId, Map<String, Object> metrics) {
        if (reactiveRedisTemplate == null) return Mono.empty();

        String key = METRICS_KEY_PREFIX + instanceId;

        Map<String, Object> safeMetrics = new HashMap<>();
        if (metrics != null) {
            metrics.forEach((k, v) -> {
                if (v instanceof Number || v instanceof String || v instanceof Boolean) {
                    safeMetrics.put(k, v);
                }
            });
        }
        safeMetrics.put("timestamp", System.currentTimeMillis());

        return reactiveRedisTemplate.opsForValue()
                .set(key, safeMetrics, Duration.ofSeconds(CACHE_TTL_SECONDS))
                .doOnSuccess(v -> log.info("메트릭 Redis 저장 성공: {} -> keys: {}", instanceId, safeMetrics.keySet()))
                .doOnError(e -> log.error("메트릭 Redis 저장 실패: {} -> {}", instanceId, e.getMessage()))
                .then();
    }

    /**
     * Redis에서 메트릭 제거
     */
    private Mono<Void> removeMetricsFromRedis(String instanceId) {
        if (reactiveRedisTemplate == null) return Mono.empty();

        String metricsKey = METRICS_KEY_PREFIX + instanceId;
        return reactiveRedisTemplate.delete(metricsKey).then();
    }

    /**
     * Redis에서 건강한 인스턴스 목록 조회 - 타입 안전
     */
    private Mono<List<LoadBalancedServiceBatchInstance>> getHealthyInstances(String targetServiceId) {
        List<LoadBalancedServiceBatchInstance> instances = getDiscoveredInstances(targetServiceId);
        if (reactiveRedisTemplate == null) {
            return Mono.just(instances.stream().filter(this::locallyHealthy).toList());
        }

        return Flux.fromIterable(instances).flatMap(this::checkInstanceHealthInRedis).collectList();
    }

    private List<LoadBalancedServiceBatchInstance> getDiscoveredInstances(String targetServiceId) {
        try {
            return discoveryClient.getInstances(targetServiceId).stream()
                    .map(LoadBalancedServiceBatchInstance::new)
                    .collect(Collectors.toList());
        } catch (Exception e) {
            log.error("Eureka 인스턴스 조회 실패 ({}): {}", targetServiceId, e.getMessage());
            return Collections.emptyList();
        }
    }

    /**
     * Redis에서 개별 인스턴스 헬스 상태 확인 - 완전 NPE 방지 버전
     */
    private Mono<LoadBalancedServiceBatchInstance> checkInstanceHealthInRedis(LoadBalancedServiceBatchInstance instance) {
        String key = HEALTH_KEY_PREFIX + instance.getInstanceId();
        HealthSample local = freshLocalSample(instance);
        if (local != null) {
            return local.healthy() ? Mono.just(instance) : Mono.empty();
        }
        return Mono.defer(() -> {
                    var ops = reactiveRedisTemplate.opsForValue();
                    Mono<Object> value = ops == null ? null : ops.get(key);
                    return value == null ? Mono.empty() : value;
                })
                .timeout(REDIS_TIMEOUT)
                .filter(value -> value instanceof Map<?, ?> data && data.get("isHealthy") instanceof Boolean)
                .map(value -> (Map<?, ?>) value)
                .map(data -> Boolean.TRUE.equals(data.get("isHealthy")))
                .switchIfEmpty(Mono.fromSupplier(() -> locallyHealthy(instance)))
                .onErrorResume(error -> Mono.fromSupplier(() -> locallyHealthy(instance)))
                .filter(Boolean::booleanValue)
                .map(healthy -> instance);
    }

    private boolean locallyHealthy(LoadBalancedServiceBatchInstance instance) {
        HealthSample sample = freshLocalSample(instance);
        return sample != null && sample.healthy();
    }

    private HealthSample freshLocalSample(LoadBalancedServiceBatchInstance instance) {
        HealthSample sample = localHealth.get(instance.getInstanceId());
        return sample != null && System.nanoTime() - sample.checkedAt() <= TimeUnit.SECONDS.toNanos(CACHE_TTL_SECONDS)
                ? sample : null;
    }

    /**
     * Redis에서 모든 인스턴스의 메트릭 정보 조회
     */
    @Override
    public Mono<Map<String, Map<String, Object>>> getAllMetricsFromRedis() {
        if (reactiveRedisTemplate == null) {
            return Mono.just(new HashMap<>());
        }

        List<String> keys = getDiscoveredInstances(this.serviceId).stream()
                .map(instance -> METRICS_KEY_PREFIX + instance.getInstanceId())
                .collect(Collectors.toList());

        if (keys.isEmpty()) {
            return Mono.just(new HashMap<>());
        }

        var valueOps = reactiveRedisTemplate.opsForValue();
        if (valueOps == null) {
            return Mono.just(new HashMap<>());
        }

        Mono<List<Object>> metricsMono = valueOps.multiGet(keys);
        if (metricsMono == null) {
            return Mono.just(new HashMap<>());
        }

        return metricsMono.timeout(REDIS_TIMEOUT)
                .map(values -> {
                    Map<String, Map<String, Object>> allMetrics = new HashMap<>();
                    if (values == null) {
                        return allMetrics;
                    }

                    for (int i = 0; i < keys.size() && i < values.size(); i++) {
                        if (values.get(i) != null) {
                            String instanceId = keys.get(i).replace(METRICS_KEY_PREFIX, "");
                            allMetrics.put(instanceId, (Map<String, Object>) values.get(i));
                        }
                    }

                    return allMetrics;
                })
                .switchIfEmpty(Mono.just(new HashMap<>()))
                .onErrorReturn(new HashMap<>());
    }

    /**
     * 로드밸런서 상태 요약 (가중치 정보 포함)
     */
    @Override
    public Mono<Map<String, Object>> getDetailedStatusFromRedis() {
        return Mono.zip(Mono.defer(this::getAllMetricsFromRedis).onErrorReturn(Map.of()),
                        getHealthyInstances(serviceId), getHealthyInstances(serviceBackupId))
                .map(snapshot -> {
                    Map<String, Map<String, Object>> allMetrics = snapshot.getT1();
                    Set<String> healthyIds = snapshot.getT2().stream().map(ServiceInstance::getInstanceId).collect(Collectors.toSet());
                    Map<String, Object> status = new HashMap<>();

                    List<Map<String, Object>> instances = getDiscoveredInstances(this.serviceId).stream()
                            .map(instance -> {
                                Map<String, Object> instanceInfo = new HashMap<>();
                                instanceInfo.put("instanceId", instance.getInstanceId());
                                instanceInfo.put("host", instance.getHost());
                                instanceInfo.put("port", instance.getPort());
                                instanceInfo.put("isHealthy", healthyIds.contains(instance.getInstanceId()));
                                instanceInfo.put("uri", instance.getUri().toString());

                                // Redis에서 메트릭 정보 추가
                                Map<String, Object> metrics = allMetrics.get(instance.getInstanceId());
                                if (metrics != null) {
                                    double loadScore = metrics.get("loadScore") instanceof Number ?
                                            ((Number) metrics.get("loadScore")).doubleValue() : 100.0;
                                    double weight = calculateWeight(loadScore);

                                    instanceInfo.put("loadScore", loadScore);
                                    instanceInfo.put("weight", weight);
                                    instanceInfo.put("cpuUsage", metrics.get("cpuUsage"));
                                    instanceInfo.put("memoryUsage", metrics.get("memoryUsage"));
                                    instanceInfo.put("activeThreads", metrics.get("activeThreads"));
                                    instanceInfo.put("responseTime", metrics.get("responseTime"));
                                    instanceInfo.put("requestCount", metrics.get("requestCount"));
                                    instanceInfo.put("lastUpdated", metrics.get("timestamp"));
                                    instanceInfo.put("dataSource", "REDIS");
                                } else {
                                    instanceInfo.put("loadScore", 100.0);
                                    instanceInfo.put("weight", MIN_WEIGHT);
                                    instanceInfo.put("metricsStatus", "NO_REDIS_DATA");
                                    instanceInfo.put("dataSource", "LOCAL");
                                }

                                return instanceInfo;
                            })
                            .collect(Collectors.toList());

                    status.put("serviceId", serviceId);
                    status.put("backupServiceId", serviceBackupId);
                    status.put("strategy", LOAD_BALANCING_STRATEGY);
                    status.put("totalInstances", getDiscoveredInstances(this.serviceId).size());
                    status.put("healthyInstances", healthyIds.size());
                    status.put("healthyPrimaryWorkerIds", healthyIds.stream().sorted().toList());
                    status.put("backupInstances", getDiscoveredInstances(serviceBackupId).size());
                    status.put("healthyBackupInstances", snapshot.getT3().size());
                    status.put("metricsAvailableInstances", allMetrics.size());
                    status.put("instances", instances);
                    status.put("timestamp", System.currentTimeMillis());
                    status.put("cacheSource", "REDIS");
                    status.put("redisEnabled", reactiveRedisTemplate != null);
                    status.put("weightRange", Map.of("min", MIN_WEIGHT, "max", MAX_WEIGHT));

                    return status;
                });
    }

    /**
     * 동기 버전 메트릭 조회 - 타입 안전
     */
    @Override
    public Map<String, Map<String, Object>> getAllMetrics() {
        Map<String, Map<String, Object>> result = getAllMetricsFromRedis()
                .block(Duration.ofSeconds(2));
        return result != null ? result : new HashMap<>();
    }

    @Override
    public Map<String, Object> getDetailedStatus() {
        Map<String, Object> result = getDetailedStatusFromRedis()
                .block(Duration.ofSeconds(2));
        return result != null ? result : new HashMap<>();
    }
}
