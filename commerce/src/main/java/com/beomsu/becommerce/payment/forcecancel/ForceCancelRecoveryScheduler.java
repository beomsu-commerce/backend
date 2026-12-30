package com.beomsu.becommerce.payment.forcecancel;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 강제 취소 복구의 주기. 결제 복구와 같은 스위치({@code app.recovery.enabled})를 쓴다.
 *
 * <p>{@code @Scheduled} 를 쓰지 않는다. 기본 스케줄러는 스레드 하나라 결제 복구의 느린 조회 뒤에 밀린다.
 * 스케줄러를 빈으로 등록하면 부트의 기본 스케줄러가 빠지므로 여기서만 쥔다.
 */
@Component
@ConditionalOnProperty(name = "app.recovery.enabled", havingValue = "true")
class ForceCancelRecoveryScheduler {

    private final ForceCancelRecovery recovery;
    private final Duration interval;
    private final ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();

    ForceCancelRecoveryScheduler(ForceCancelRecovery recovery,
                                 @Value("${app.force-cancel.recovery-interval:1m}") Duration interval) {
        this.recovery = recovery;
        this.interval = interval;
    }

    @PostConstruct
    void start() {
        scheduler.setThreadNamePrefix("force-cancel-recovery-");
        scheduler.initialize();
        scheduler.scheduleWithFixedDelay(recovery::recover, scheduler.getClock().instant().plus(interval), interval);
    }

    @PreDestroy
    void stop() {
        scheduler.shutdown();
    }
}
