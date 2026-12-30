package com.beomsu.becommerce.payment;

/**
 * 고객 취소를 요청한 쪽이 결제의 두 트랜잭션에 끼우는 일(ADR-098). payment 는 order 에 기대지 않으므로 여기서 정하고
 * order 가 구현해 넘긴다. 두 메서드 모두 부른 쪽의 트랜잭션에 참여한다. 새 트랜잭션을 열지 않는다.
 */
public interface CustomerCancelHook {

    /** 보상 태스크처럼 남길 것이 없는 취소. */
    CustomerCancelHook NONE = new CustomerCancelHook() {
        @Override
        public void beforeSend(int cancelSeq) {
        }

        @Override
        public void applied() {
        }
    };

    /**
     * 순번을 정한 트랜잭션에서 순번을 읽은 뒤에 부른다. PG에 보내면 안 되면 예외를 던진다.
     *
     * @param cancelSeq 이번 PG 취소의 멱등키에 들어갈 고객 취소 순번
     */
    void beforeSend(int cancelSeq);

    /** 장부 반영 트랜잭션에서 반영이 정해진 뒤에 부른다. 여기서 실패하면 장부 반영이 롤백된다. */
    void applied();
}
