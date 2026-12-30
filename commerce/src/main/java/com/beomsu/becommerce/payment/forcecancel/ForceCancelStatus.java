package com.beomsu.becommerce.payment.forcecancel;

/**
 * 강제취소 요청의 상태(ADR-095 1번).
 *
 * <p>REQUESTED → EXECUTING(승인 커밋) → EXECUTED. 보내지 않았으면 REQUESTED 로 돌아오고, PG 가 거절을 확정하면
 * FAILED, 결과를 모르면 OUTCOME_UNKNOWN 이다. 선언 순서는 DB ENUM 과 같아 값은 뒤에만 더한다.
 */
public enum ForceCancelStatus {
    REQUESTED,
    EXECUTED,
    REJECTED,
    EXECUTING,
    FAILED,
    OUTCOME_UNKNOWN
}
