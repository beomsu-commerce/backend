package com.beomsu.becommerce.payment.pg;

import java.time.Instant;

/** PG 결제 조회의 취소 이력 한 건. {@code status} 는 PG 의 값 그대로다(토스 {@code cancelStatus}). */
public record PgCancelEntry(String reason, long amount, String status, Instant canceledAt, String transactionKey) {
}
