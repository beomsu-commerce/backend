package com.beomsu.becommerce.payment.pg;

/**
 * PG 취소 결과. transactionKey는 취소 건마다 PG가 발급한다.
 *
 * @param alreadyCanceled 이번 요청이 취소한 것이 아니라 "이미 취소됨" 응답을 성공으로 옮긴 결과. PG 잔액이 0이라는 뜻이다
 */
public record PgCancelResult(String transactionKey, boolean alreadyCanceled) {

    public PgCancelResult(String transactionKey) {
        this(transactionKey, false);
    }
}
