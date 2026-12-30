package com.beomsu.becommerce.order.internal;

import java.time.Instant;
import java.util.List;

/**
 * 주문 상세 뷰 — {@code GET /api/v1/orders/{orderNo}}의 응답 본문(10-API-스펙 §1).
 *
 * <p>주문 애그리거트를 그대로 노출하지 않는 읽기 전용 record다. 결제 상태({@code paymentStatus})를
 * 함께 실어, 승인 결과(특히 202 UNKNOWN)를 이 조회로 확인할 수 있게 한다. 결제 시도가 없으면 null.
 * {@code lastCancel} 은 마지막 취소의 상태라, 취소 결과를 받지 못한 고객이 다시 요청하지 않아도 알 수 있다(ADR-099).
 * 취소한 적이 없으면 null.
 */
public record OrderDetailView(String orderNo, String status, long totalAmount,
                              List<OrderItemView> items, String paymentStatus,
                              Instant expiresAt, Instant createdAt, LastCancel lastCancel) {

    /**
     * @param status      {@code CHECKING}(환불됐는지 확인 중), {@code NOT_REFUNDED}(환불 안 됨), {@code PROCESSING}(환불됐고
     *                    처리 중), {@code COMPLETED}, {@code CONTACT_SUPPORT}(담당자가 마감, 문의 필요)
     * @param cardAmount  이 취소의 카드 몫
     * @param orderItemId 줄 취소면 그 줄, 금액 취소면 null
     */
    public record LastCancel(String status, long cardAmount, Long orderItemId, Instant requestedAt) {

        static LastCancel of(CustomerCancel cancel) {
            String status = switch (cancel.getStatus()) {
                case SENDING, OUTCOME_UNKNOWN -> cancel.refundConfirmed() ? "PROCESSING" : "CHECKING";
                case NOT_CANCELED -> "NOT_REFUNDED";
                case SETTLING -> "PROCESSING";
                case SETTLED -> "COMPLETED";
                case CLOSED_BY_OPERATOR -> "CONTACT_SUPPORT";
            };
            return new LastCancel(status, cancel.getPlanCard(), cancel.getOrderItemId(), cancel.getCreatedAt());
        }
    }
}
