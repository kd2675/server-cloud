package com.example.cloud.common.fallback;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import lombok.extern.slf4j.Slf4j;
import org.example.core.response.base.dto.ResponseErrorDTO;
import org.example.core.response.base.exception.GeneralException;
import org.example.core.response.base.vo.Code;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.Exceptions;
import reactor.core.publisher.Mono;

import java.util.HashMap;
import java.util.Map;

import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.CIRCUITBREAKER_EXECUTION_EXCEPTION_ATTR;

@Slf4j
@RestController
@RequestMapping("/fallback")
public class FallbackController {
    @GetMapping
    public Mono<ResponseErrorDTO> fallback() {
        return Mono.error(new GeneralException(Code.SERVER_DOWN));
    }

    @RequestMapping("/service-batch/**")
    public ResponseEntity<Map<String, Object>> serviceBatchFallback(ServerWebExchange exchange) {
        Throwable failure = exchange.getAttribute(CIRCUITBREAKER_EXECUTION_EXCEPTION_ATTR);
        String status = failure != null && Exceptions.unwrap(failure) instanceof CallNotPermittedException
                ? "CIRCUIT_BREAKER_OPEN" : "SERVICE_UNAVAILABLE";
        log.warn("Batch request unavailable: requestId={}, status={}", exchange.getRequest().getId(), status);

        Map<String, Object> fallbackResponse = new HashMap<>();
        fallbackResponse.put("status", status);
        fallbackResponse.put("message", "service-batch 서비스가 일시적으로 이용 불가능합니다.");
        fallbackResponse.put("timestamp", System.currentTimeMillis());
        fallbackResponse.put("fallback", true);

        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(fallbackResponse);
    }

//    @RequestMapping("/service-batch")
//    public Mono<ResponseEntity<ResponseErrorDTO>> serviceBatchFallbackGet() {
//        log.warn("🔴 Service-Batch Circuit Breaker 발동 - GET 요청 Fallback 처리");
//
//        return Mono.error(new GeneralException(Code.SERVER_DOWN));
//    }

}
