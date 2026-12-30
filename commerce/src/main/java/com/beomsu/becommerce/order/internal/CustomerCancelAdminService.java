package com.beomsu.becommerce.order.internal;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

import java.time.Instant;

/** 정산이 남은 고객 취소의 조회와 사람의 마감(ADR-098). */
@Service
public class CustomerCancelAdminService {

    private static final int MAX_REASON_LENGTH = 500;

    public record CustomerCancelView(long id, String orderNo, Long orderItemId, Long cancelAmount,
                                     long planPoint, long planWallet, long planCard, CustomerCancelStatus status,
                                     int retryCount, Instant nextRetryAt, String lastError, Instant createdAt,
                                     String closedBy, String closeReason, Instant closedAt, Long unrecoveredEarn) {
        static CustomerCancelView of(CustomerCancel c) {
            return new CustomerCancelView(c.getId(), c.getOrderNo(), c.getOrderItemId(), c.getCancelAmount(),
                    c.getPlanPoint(), c.getPlanWallet(), c.getPlanCard(), c.getStatus(), c.getRetryCount(),
                    c.getNextRetryAt(), c.getLastError(), c.getCreatedAt(), c.getClosedBy(), c.getCloseReason(),
                    c.getClosedAt(), c.getUnrecoveredEarn());
        }
    }

    private final CustomerCancelRepository customerCancels;
    private final CancelCloseTx closeTx;

    CustomerCancelAdminService(CustomerCancelRepository customerCancels, CancelCloseTx closeTx) {
        this.customerCancels = customerCancels;
        this.closeTx = closeTx;
    }

    public Page<CustomerCancelView> list(CustomerCancelStatus status, Pageable pageable) {
        return customerCancels.findByStatus(status, pageable).map(CustomerCancelView::of);
    }

    /** 주문번호는 마감 트랜잭션 밖에서 읽는다. 안에서 먼저 읽으면 잠근 뒤의 조회가 옛 값을 본다. */
    public CustomerCancelView close(long id, String reason, String admin) {
        if (reason == null || reason.isBlank() || reason.length() > MAX_REASON_LENGTH) {
            throw new OrderException("INVALID_REQUEST", "reason 은 1자 이상 %d자 이하입니다.".formatted(MAX_REASON_LENGTH));
        }
        String orderNo = customerCancels.findById(id).orElseThrow(() -> notFound(id)).getOrderNo();
        return closeTx.close(orderNo, id, admin, reason);
    }

    static OrderException notFound(long id) {
        return new OrderException("CUSTOMER_CANCEL_NOT_FOUND", "취소 항목이 없습니다: " + id);
    }
}
