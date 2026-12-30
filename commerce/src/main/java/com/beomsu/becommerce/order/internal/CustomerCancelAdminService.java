package com.beomsu.becommerce.order.internal;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

import java.time.Instant;

/** 마치지 못한 고객 취소의 조회, 사람의 확정과 마감(ADR-098, ADR-099). */
@Service
public class CustomerCancelAdminService {

    private static final int MAX_REASON_LENGTH = 500;
    private static final int MAX_TRANSACTION_KEY_LENGTH = 200;

    /** 결과를 모르는 취소의 확정. 장부를 움직이지 않는 마감은 {@link #close} 다. */
    public enum Decision { REFUNDED, NOT_REFUNDED }

    public record CustomerCancelView(long id, String orderNo, Long orderItemId, Long cancelAmount,
                                     long planPoint, long planWallet, long planCard, CustomerCancelStatus status,
                                     int retryCount, Instant nextRetryAt, String lastError, Instant createdAt,
                                     String closedBy, String closeReason, Instant closedAt, Long unrecoveredEarn,
                                     Long paymentId, Integer cancelSeq, String marker, Instant leaseUntil,
                                     String unknownReason, String pgTransactionKey, Instant settlingAt,
                                     String resolvedBy, String resolveReason, Instant resolvedAt) {
        static CustomerCancelView of(CustomerCancel c) {
            return new CustomerCancelView(c.getId(), c.getOrderNo(), c.getOrderItemId(), c.getCancelAmount(),
                    c.getPlanPoint(), c.getPlanWallet(), c.getPlanCard(), c.getStatus(), c.getRetryCount(),
                    c.getNextRetryAt(), c.getLastError(), c.getCreatedAt(), c.getClosedBy(), c.getCloseReason(),
                    c.getClosedAt(), c.getUnrecoveredEarn(), c.getPaymentId(), c.getCancelSeq(), c.getMarker(),
                    c.getLeaseUntil(), c.getUnknownReason(), c.getPgTransactionKey(), c.getSettlingAt(),
                    c.getResolvedBy(), c.getResolveReason(), c.getResolvedAt());
        }
    }

    private final CustomerCancelRepository customerCancels;
    private final CancelCloseTx closeTx;
    private final CancelService cancelService;

    CustomerCancelAdminService(CustomerCancelRepository customerCancels, CancelCloseTx closeTx,
                               CancelService cancelService) {
        this.customerCancels = customerCancels;
        this.closeTx = closeTx;
        this.cancelService = cancelService;
    }

    public Page<CustomerCancelView> list(CustomerCancelStatus status, Pageable pageable) {
        return customerCancels.findByStatus(status, pageable).map(CustomerCancelView::of);
    }

    /** 주문번호는 마감 트랜잭션 밖에서 읽는다. 안에서 먼저 읽으면 잠근 뒤의 조회가 옛 값을 본다. */
    public CustomerCancelView close(long id, String reason, String admin) {
        requireReason(reason);
        String orderNo = customerCancels.findById(id).orElseThrow(() -> notFound(id)).getOrderNo();
        return closeTx.close(orderNo, id, admin, reason);
    }

    /**
     * 결과를 모르는 취소의 확정(ADR-099). PG 를 조회해 확인한다.
     *
     * @param pgTransactionKey   {@code REFUNDED} 일 때 PG 거래키
     * @param confirmedPgBalance {@code NOT_REFUNDED} 인데 PG 잔액이 장부와 다를 때 확인해 다시 보내는 값
     */
    public CustomerCancelView resolve(long id, Decision decision, String reason, String pgTransactionKey,
                                      Long confirmedPgBalance, String admin) {
        requireReason(reason);
        if (decision == null) {
            throw new OrderException("INVALID_REQUEST", "decision 은 REFUNDED 나 NOT_REFUNDED 입니다.");
        }
        String key = pgTransactionKey == null ? "" : pgTransactionKey.strip();
        if (decision == Decision.REFUNDED && (key.isEmpty() || key.length() > MAX_TRANSACTION_KEY_LENGTH)) {
            throw new OrderException("INVALID_REQUEST",
                    "pgTransactionKey 는 1자 이상 %d자 이하입니다.".formatted(MAX_TRANSACTION_KEY_LENGTH));
        }
        String orderNo = customerCancels.findById(id).orElseThrow(() -> notFound(id)).getOrderNo();
        if (decision == Decision.REFUNDED) {
            cancelService.confirmRefunded(id, orderNo, key, admin, reason);
        } else {
            cancelService.confirmNotRefunded(id, confirmedPgBalance, admin, reason);
        }
        return CustomerCancelView.of(customerCancels.findById(id).orElseThrow(() -> notFound(id)));
    }

    private static void requireReason(String reason) {
        if (reason == null || reason.isBlank() || reason.length() > MAX_REASON_LENGTH) {
            throw new OrderException("INVALID_REQUEST", "reason 은 1자 이상 %d자 이하입니다.".formatted(MAX_REASON_LENGTH));
        }
    }

    static OrderException notFound(long id) {
        return new OrderException("CUSTOMER_CANCEL_NOT_FOUND", "취소 항목이 없습니다: " + id);
    }
}
