package com.beomsu.becommerce.payment;

import java.time.Instant;

/**
 * 고객 취소를 요청한 쪽이 결제의 두 트랜잭션에 끼우는 일(ADR-098, ADR-099). payment 는 order 에 기대지 않으므로 여기서 정하고
 * order 가 구현해 넘긴다. 두 메서드 모두 부른 쪽의 트랜잭션에 참여한다. 새 트랜잭션을 열지 않는다.
 */
public interface CustomerCancelHook {

    /** 보상 태스크처럼 남길 것이 없는 취소. */
    CustomerCancelHook NONE = new CustomerCancelHook() {
        @Override
        public SendSlip beforeSend(Long paymentId, int cancelSeq) {
            return null;
        }

        @Override
        public void applied(String transactionKey) {
        }
    };

    /**
     * PG 에 보낼 때 쓰는 값.
     *
     * @param pgReason   PG 에 보낼 사유. 장부 이력에는 고객의 사유만 남긴다
     * @param leaseUntil 이 시각까지 남은 시간이 PG 시간 제한보다 짧으면 보내지 않는다
     */
    record SendSlip(String pgReason, Instant leaseUntil) {
    }

    /**
     * 순번을 정한 트랜잭션에서 순번을 읽은 뒤에 부른다. PG에 보내면 안 되면 예외를 던진다.
     *
     * @param paymentId 취소할 결제
     * @param cancelSeq 이번 PG 취소의 멱등키에 들어갈 고객 취소 순번
     * @return 보낼 때 쓸 값. 남길 것이 없는 취소는 null
     */
    SendSlip beforeSend(Long paymentId, int cancelSeq);

    /**
     * 장부 반영 트랜잭션에서 반영이 정해진 뒤에 부른다. 여기서 실패하면 장부 반영이 롤백된다.
     *
     * @param transactionKey PG 가 이 취소에 준 거래키
     */
    void applied(String transactionKey);
}
