package com.beomsu.becommerce.payment;

/**
 * 강제 취소가 장부에 반영됐다(ADR-097). 반영한 트랜잭션에서 한 번 발행한다.
 *
 * <p>{@link PaymentCanceledEvent} 는 고객 취소에서도 나와 구분할 수 없어 따로 둔다. 전액 여부는 담지 않는다.
 * 발행한 뒤 고객 취소가 끼면 틀린 값이 되므로 받는 쪽이 지금 잔액을 읽는다. Kafka 로 내보내지 않는다.
 */
public record PaymentForceCanceledEvent(long requestId, String orderNo, long paymentId, long cancelAmount) {
}
