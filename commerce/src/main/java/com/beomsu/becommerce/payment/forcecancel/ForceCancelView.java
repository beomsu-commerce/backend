package com.beomsu.becommerce.payment.forcecancel;

import java.time.Instant;

/**
 * 운영 어드민에 노출하는 강제취소 요청 뷰(엔티티 직접 노출 대신 필요한 필드만).
 * {@code approvedBy}는 승인 · 거부 전이면 null이다. {@code failureReason} 은 마지막 실패 · 결과 모름의 사유다.
 */
public record ForceCancelView(Long id, long paymentId, long cancelAmount, String status,
                              String requestedBy, String approvedBy, String failureReason,
                              Instant approvedAt, String resolvedBy, String resolveNote,
                              String pgTransactionKey) {

    static ForceCancelView of(ForceCancelRequest req) {
        return new ForceCancelView(req.getId(), req.getPaymentId(), req.getCancelAmount(),
                req.getStatus().name(), req.getRequestedBy(), req.getApprovedBy(), req.getFailureReason(),
                req.getApprovedAt(), req.getResolvedBy(), req.getResolveNote(), req.getPgTransactionKey());
    }
}
