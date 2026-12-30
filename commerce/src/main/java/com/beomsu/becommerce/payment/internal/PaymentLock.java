package com.beomsu.becommerce.payment.internal;

/** {@link PaymentRepository} 의 잠금 조각. */
public interface PaymentLock {

    /**
     * 결제 행을 {@code FOR UPDATE} 로 다시 읽는다. 같은 트랜잭션에서 이미 읽은 엔티티(보상 실행기의 바깥
     * 트랜잭션)도 잠금 조회의 최신 값으로 바뀐다. 잠금 조회 쿼리는 관리 중인 엔티티의 값을 바꾸지 않는다.
     */
    void lockForUpdate(Payment payment);
}
