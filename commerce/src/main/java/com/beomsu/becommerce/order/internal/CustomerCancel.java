package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.shared.AppClock;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Duration;
import java.time.Instant;

/**
 * 고객 취소 한 건(ADR-098). 계획, 결과, 상태를 담는다. 정산이 끊겨도 이 행으로 이어서 마치고, 같은 키의 재요청에 답한다.
 *
 * <p>상태는 주문 행을 잠근 다음 이 행을 잠근 트랜잭션에서만 바꾼다.
 */
@Entity
@Table(name = "customer_cancels",
        uniqueConstraints = @UniqueConstraint(name = "uk_customer_cancels_request", columnNames = {"orderNo", "requestKey"}))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class CustomerCancel {

    /** 요청이 스스로 정산할 시간. 이보다 오래 SETTLING 이면 배치가 잇는다. */
    static final Duration FIRST_RETRY_AFTER = Duration.ofMinutes(1);
    private static final Duration MAX_RETRY_DELAY = Duration.ofHours(1);

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 64)
    private String orderNo;

    @Column(nullable = false, length = 64)
    private String requestKey;

    /** 줄 취소면 그 줄, 금액 취소면 null. */
    private Long orderItemId;

    /** 금액 취소의 요청 금액, 줄 취소면 null. */
    private Long cancelAmount;

    @Column(nullable = false)
    private long planPoint;

    @Column(nullable = false)
    private long planWallet;

    @Column(nullable = false)
    private long planCard;

    @Column(nullable = false)
    private boolean planFully;

    private Long lineRefund;

    @Column(length = 10)
    private String belowMinimumPolicy;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private CustomerCancelStatus status;

    private Long refundedPoint;

    private Long refundedWallet;

    private Boolean fullyCanceled;

    @Column(length = 30)
    private String orderStatus;

    @Column(nullable = false)
    private int retryCount;

    @Column(nullable = false)
    private Instant nextRetryAt;

    @Column(length = 100)
    private String lastError;

    @Column(length = 100)
    private String closedBy;

    @Column(length = 500)
    private String closeReason;

    private Instant closedAt;

    /** 마감 때 걷지 못한 적립. */
    private Long unrecoveredEarn;

    @Column(nullable = false)
    private Instant createdAt;

    static CustomerCancel settling(String orderNo, CancelTx.Plan plan) {
        CustomerCancel cancel = new CustomerCancel();
        cancel.orderNo = orderNo;
        cancel.requestKey = plan.request().requestKey();
        cancel.orderItemId = plan.request().orderItemId();
        cancel.cancelAmount = plan.request().amount();
        cancel.planPoint = plan.alloc().fromPoint();
        cancel.planWallet = plan.alloc().fromWallet();
        cancel.planCard = plan.alloc().fromCard();
        cancel.planFully = plan.fully();
        cancel.lineRefund = plan.line() == null ? null : plan.line().refund();
        cancel.belowMinimumPolicy = plan.policy() == null ? null : plan.policy().name();
        cancel.status = CustomerCancelStatus.SETTLING;
        cancel.createdAt = AppClock.now();
        cancel.nextRetryAt = cancel.createdAt.plus(FIRST_RETRY_AFTER);
        return cancel;
    }

    void settled(CancelResult result) {
        this.status = CustomerCancelStatus.SETTLED;
        this.refundedPoint = result.refundedPoint();
        this.refundedWallet = result.refundedWallet();
        this.fullyCanceled = result.fullyCanceled();
        this.orderStatus = result.orderStatus().name();
    }

    /** 끝난 취소의 결과. {@code SETTLED} 에서만 부른다. */
    CancelResult result() {
        return new CancelResult(orderNo, OrderStatus.valueOf(orderStatus),
                refundedPoint, refundedWallet, planCard, fullyCanceled);
    }

    /** 실패를 적고 다음 시각을 1분에서 1시간까지 두 배씩 늘린다. 횟수 상한은 없다. */
    void failed(String errorKind) {
        retryCount++;
        Duration delay = FIRST_RETRY_AFTER.multipliedBy(1L << Math.min(retryCount - 1, 6));
        nextRetryAt = AppClock.now().plus(delay.compareTo(MAX_RETRY_DELAY) > 0 ? MAX_RETRY_DELAY : delay);
        lastError = errorKind.length() > 100 ? errorKind.substring(0, 100) : errorKind;
    }

    void close(String admin, String reason, long unrecoveredEarn) {
        this.status = CustomerCancelStatus.CLOSED_BY_OPERATOR;
        this.closedBy = admin;
        this.closeReason = reason;
        this.closedAt = AppClock.now();
        this.unrecoveredEarn = unrecoveredEarn;
    }
}
