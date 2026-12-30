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
 * 정산이 남은 고객 취소를 이어서 마치는 주기(ADR-098). 결제 복구와 같은 스위치({@code app.recovery.enabled})를 쓴다.
 *
 * <p>{@code @Scheduled} 를 쓰지 않는다. 기본 스케줄러는 스레드 하나라 결제 복구의 느린 조회 뒤에 밀린다.
 */
@Component
@ConditionalOnProperty(name = "app.recovery.enabled", havingValue = "true")
class CancelSettlementScheduler {

    private static final int BATCH_SIZE = 100;

    private final CancelService cancelService;
    private final Duration interval;
    private final ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();

    CancelSettlementScheduler(CancelService cancelService,
                              @Value("${app.cancel.settlement-interval:1m}") Duration interval) {
        this.cancelService = cancelService;
        this.interval = interval;
    }

    @PostConstruct
    void start() {
        scheduler.setThreadNamePrefix("cancel-settlement-");
        scheduler.initialize();
        scheduler.scheduleWithFixedDelay(() -> cancelService.settleOverdue(BATCH_SIZE),
                scheduler.getClock().instant().plus(interval), interval);
    }

    @PreDestroy
    void stop() {
        scheduler.shutdown();
    }
}
