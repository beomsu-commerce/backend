package com.beomsu.becommerce.payment.internal;

import com.beomsu.becommerce.payment.PaymentException;
import com.beomsu.becommerce.payment.pg.PgCancelNotRetryableException;
import com.beomsu.becommerce.payment.pg.PgCancelNotSent;
import com.beomsu.becommerce.payment.pg.PgCancelUnsupportedException;
import com.beomsu.becommerce.payment.pg.PgUnreachableException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;

/**
 * PG 취소 호출의 실패를 오류 코드로 옮긴다. 고객 취소와 강제 취소가 함께 쓴다(ADR-095 4번).
 *
 * <p>보내지 않았음이 확실한 것과 PG 가 거절을 확정한 것만 따로 부르고, 나머지는 전부 결과 모름이다.
 * PG 예외의 메시지에는 URL 과 paymentKey 가 들어갈 수 있어 옮기지 않는다.
 */
public final class CancelFailures {

    private static final Logger log = LoggerFactory.getLogger(CancelFailures.class);

    private CancelFailures() {
    }

    public static PaymentException classify(RuntimeException e) {
        if (e instanceof CallNotPermittedException) {
            return new PaymentException("CANCEL_CIRCUIT_OPEN",
                    "PG 취소 서킷이 열려 보내지 않았습니다. 잠시 후 다시 시도하세요.");
        }
        if (e instanceof PgCancelUnsupportedException) {
            return new PaymentException("CANCEL_CONNECT_FAILED",
                    "이 PG는 취소를 지원하지 않아 보내지 않았습니다. 다시 보내도 결과가 같습니다.");
        }
        if (e instanceof PgCancelNotSent) {
            return new PaymentException("CANCEL_CONNECT_FAILED",
                    "승인한 PG로 보낼 경로가 없어 취소를 보내지 않았습니다.");
        }
        if (e instanceof PgUnreachableException
                || (e instanceof ResourceAccessException && PgUnreachableException.isConnectFailure(e))) {
            return new PaymentException("CANCEL_CONNECT_FAILED", "PG에 연결하지 못해 취소를 보내지 않았습니다.");
        }
        if (e instanceof PgCancelNotRetryableException) {
            return new PaymentException("CANCEL_NOT_RETRYABLE", e.getMessage());
        }
        String cause = e instanceof HttpStatusCodeException http
                ? "HTTP " + http.getStatusCode().value() : e.getClass().getSimpleName();
        log.warn("PG 취소 결과 모름: {}", cause);
        return new PaymentException("CANCEL_OUTCOME_UNKNOWN",
                "PG 취소 결과를 확인하지 못했습니다(" + cause + "). 취소가 됐을 수 있습니다.");
    }
}
