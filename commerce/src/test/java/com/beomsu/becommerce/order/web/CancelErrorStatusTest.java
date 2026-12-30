package com.beomsu.becommerce.order.web;

import com.beomsu.becommerce.payment.PaymentException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

/** 취소 오류의 HTTP 상태(ADR-095 4번). 매핑에 없는 코드는 400으로 떨어지므로 여기서 고정한다. */
class CancelErrorStatusTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @ParameterizedTest
    @CsvSource({
            "CANCEL_CIRCUIT_OPEN, 503",
            "CANCEL_CONNECT_FAILED, 503",
            "CANCEL_STATE_MISMATCH, 409",
            "CANCEL_NOT_RETRYABLE, 409",
            "CANCEL_OUTCOME_UNKNOWN, 504",
            "PAYMENT_UNRESOLVED, 409",
            "PAYMENT_ALREADY_SETTLED, 409",
            "CANCEL_IN_PROGRESS, 409",
            "PREVIOUS_CANCEL_UNRESOLVED, 409",
            "CANCEL_NOT_PERFORMED, 409",
            "CANCEL_RESOLUTION_REJECTED, 409",
            "CANCEL_BALANCE_CONFIRM_REQUIRED, 409",
            "CANCEL_LOOKUP_UNAVAILABLE, 503",
            "INVALID_STATE_TRANSITION, 409",
            "DUPLICATE_REQUEST, 409",
            "MAKER_CHECKER_VIOLATION, 403",
            "FORCE_CANCEL_NOT_FOUND, 404",
            "INVALID_RESOLUTION, 400",
            "CANCEL_SETTLEMENT_PENDING, 202",
            "CANCEL_CLOSED_BY_OPERATOR, 409",
            "CUSTOMER_CANCEL_ALREADY_FINISHED, 409",
            "CUSTOMER_CANCEL_NOT_FOUND, 404",
            "INVALID_REQUEST, 400"
    })
    @DisplayName("코드별 상태")
    void statusOf(String code, int status) {
        assertThat(handler.handleDomain(new PaymentException(code, "x")).getStatusCode().value()).isEqualTo(status);
    }
}
