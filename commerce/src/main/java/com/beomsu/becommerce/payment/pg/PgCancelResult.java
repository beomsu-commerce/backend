package com.beomsu.becommerce.payment.pg;

/**
 * PG 취소 결과. transactionKey는 취소 건마다 PG가 발급한다.
 *
 * <p>같은 멱등키의 재요청에는 PG가 첫 응답을 돌려주므로, 결과의 금액이 이번에 보낸 금액과 다를 수 있다.
 * 호출자는 {@code canceledAmount}를 확인한 뒤에만 반영한다(ADR-096).
 *
 * @param canceledAmount  PG가 이 응답의 취소 건에서 실제로 취소한 금액. 응답에서 확정할 수 없으면 null
 * @param alreadyCanceled 이번 요청이 취소한 것이 아니라 "이미 취소됨" 응답을 성공으로 옮긴 결과. PG 잔액이 0이라는 뜻이고
 *                        금액은 없다
 */
public record PgCancelResult(String transactionKey, Long canceledAmount, boolean alreadyCanceled) {

    public PgCancelResult(String transactionKey, Long canceledAmount) {
        this(transactionKey, canceledAmount, false);
    }
}
