package com.beomsu.becommerce.payment.internal;

import com.beomsu.becommerce.payment.pg.PgCancelNotRetryableException;
import com.beomsu.becommerce.payment.pg.PgCancelUnsupportedException;
import com.beomsu.becommerce.payment.pg.PgRouteUnavailableException;
import com.beomsu.becommerce.payment.pg.PgUnreachableException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import java.net.ConnectException;
import java.net.SocketTimeoutException;

import static org.assertj.core.api.Assertions.assertThat;

/** 고객 취소와 강제 취소가 함께 쓰는 분류(ADR-095 4번). */
class CancelFailuresTest {

    private static String code(RuntimeException e) {
        return CancelFailures.classify(e).code();
    }

    @Test
    @DisplayName("보내지 않았음이 확실한 실패")
    void notSent() {
        CircuitBreaker open = CircuitBreaker.ofDefaults("x");
        open.transitionToOpenState();
        assertThat(code(CallNotPermittedException.createCallNotPermittedException(open)))
                .isEqualTo("CANCEL_CIRCUIT_OPEN");
        assertThat(code(new ResourceAccessException("x", new ConnectException()))).isEqualTo("CANCEL_CONNECT_FAILED");
        assertThat(code(new PgUnreachableException("x", null))).isEqualTo("CANCEL_CONNECT_FAILED");
        assertThat(code(new PgRouteUnavailableException("x"))).isEqualTo("CANCEL_CONNECT_FAILED");
        assertThat(CancelFailures.classify(new PgCancelUnsupportedException("x")).getMessage()).contains("다시 보내도");
    }

    @Test
    @DisplayName("PG 가 거절을 확정")
    void rejected() {
        assertThat(code(new PgCancelNotRetryableException("NOT_CANCELABLE_PAYMENT", "x")))
                .isEqualTo("CANCEL_NOT_RETRYABLE");
    }

    @Test
    @DisplayName("타임아웃(연결 타임아웃 포함) · 4xx 모르는 코드 · 5xx · 그 밖의 예외는 결과 모름")
    void unknown() {
        String url = "I/O error on POST request for \"https://api.example/v1/payments/pk-secret/cancel\"";
        assertThat(code(new ResourceAccessException(url, new SocketTimeoutException("Connect timed out"))))
                .isEqualTo("CANCEL_OUTCOME_UNKNOWN");
        assertThat(code(new HttpClientErrorException(HttpStatus.CONFLICT))).isEqualTo("CANCEL_OUTCOME_UNKNOWN");
        assertThat(code(new HttpServerErrorException(HttpStatus.BAD_GATEWAY))).isEqualTo("CANCEL_OUTCOME_UNKNOWN");
        assertThat(code(new IllegalStateException("x"))).isEqualTo("CANCEL_OUTCOME_UNKNOWN");
        assertThat(CancelFailures.classify(new ResourceAccessException(url, new SocketTimeoutException())).getMessage())
                .doesNotContain("pk-secret", "http");
    }
}
