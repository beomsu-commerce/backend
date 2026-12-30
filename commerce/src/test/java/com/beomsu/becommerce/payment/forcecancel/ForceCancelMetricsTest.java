package com.beomsu.becommerce.payment.forcecancel;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ForceCancelMetricsTest {

    @Test
    @DisplayName("알림이 찾는 이름으로 노출되고, 가장 오래된 미확정의 나이를 초로 낸다")
    void exposesScrapeName() {
        ForceCancelRequestRepository repository = mock(ForceCancelRequestRepository.class);
        when(repository.findOldestUnresolvedApprovedAt()).thenReturn(Optional.of(Instant.now().minusSeconds(120)));
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);

        ForceCancelMetrics metrics = new ForceCancelMetrics(registry, repository);

        assertThat(registry.scrape()).contains("force_cancel_unresolved_oldest_age_seconds ");
        assertThat(metrics.oldestAgeSeconds()).isBetween(120.0, 180.0);
    }
}
