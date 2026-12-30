package com.beomsu.becommerce.order.recovery;

import com.beomsu.becommerce.order.internal.CancelService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 결과를 모르는 고객 취소를 조회로 확정하는 주기(ADR-099). 스위치는 정산 배치와 같고 스레드는 따로 쓴다. PG 가 느려도 정산이
 * 밀리지 않는다.
 */
@Component
@ConditionalOnProperty(name = "app.recovery.enabled", havingValue = "true")
class CancelOutcomeScheduler {

    /** 한 회차에 조회하는 상한. 조회는 하나씩 하고, 이어서 실패하면 회차를 멈춘다. */
    private static final int BATCH_SIZE = 20;

    private final CancelService cancelService;
    private final Duration interval;
    private final ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();

    CancelOutcomeScheduler(CancelService cancelService,
                           @Value("${app.cancel.outcome-interval:1m}") Duration interval) {
        this.cancelService = cancelService;
        this.interval = interval;
    }

    @PostConstruct
    void start() {
        scheduler.setThreadNamePrefix("cancel-outcome-");
        scheduler.initialize();
        scheduler.scheduleWithFixedDelay(() -> cancelService.checkUnknownOutcomes(BATCH_SIZE),
                scheduler.getClock().instant().plus(interval), interval);
    }

    @PreDestroy
    void stop() {
        scheduler.shutdown();
    }
}
