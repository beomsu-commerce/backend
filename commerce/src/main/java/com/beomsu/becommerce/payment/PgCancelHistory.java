package com.beomsu.becommerce.payment;

import java.time.Instant;
import java.util.List;

/**
 * 결제 한 건의 PG 취소 내역(ADR-099). order 가 {@code payment.pg} 를 보지 않고 결과 모름 취소를 판정하게 한다.
 *
 * @param pgBalance PG 에 남은 결제 금액
 */
public record PgCancelHistory(long pgBalance, List<Cancel> cancels) {

    /**
     * @param status       PG 의 취소 상태 값 그대로
     * @param usedByLedger 장부가 이 거래키를 이미 썼는지
     * @param forceCancel  사유의 표식 주인이 강제 취소인지
     */
    public record Cancel(String transactionKey, long amount, String status, String reason, Instant canceledAt,
                         boolean usedByLedger, boolean forceCancel) {
    }
}
