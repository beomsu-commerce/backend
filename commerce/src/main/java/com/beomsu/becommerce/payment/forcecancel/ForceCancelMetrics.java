package com.beomsu.becommerce.payment.forcecancel;

import com.beomsu.becommerce.shared.AppClock;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.time.Duration;

/** 끝나지 않은 강제 취소(EXECUTING · OUTCOME_UNKNOWN)의 나이. 알림 {@code ForceCancelUnresolved} 가 본다. */
@Component
class ForceCancelMetrics {

    private final ForceCancelRequestRepository repository;

    ForceCancelMetrics(MeterRegistry meterRegistry, ForceCancelRequestRepository repository) {
        this.repository = repository;
        Gauge.builder("force.cancel.unresolved.oldest.age", this, ForceCancelMetrics::oldestAgeSeconds)
                .baseUnit("seconds")
                .description("가장 오래된 미확정 강제취소의 승인 뒤 경과 시간(초). 없으면 0")
                .register(meterRegistry);
    }

    double oldestAgeSeconds() {
        return repository.findOldestUnresolvedApprovedAt()
                .map(at -> Math.max(0L, Duration.between(at, AppClock.now()).getSeconds()))
                .orElse(0L)
                .doubleValue();
    }
}
