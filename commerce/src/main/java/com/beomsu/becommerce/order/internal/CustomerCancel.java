package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.payment.CancelNotRecordedException;
import com.beomsu.becommerce.shared.AppClock;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * 고객 취소 한 건(ADR-098, ADR-099). 계획, 결과, 상태를 담는다. 카드 몫이 있으면 PG 에 보내기 전에 만든다. 결과를 모르거나
 * 정산이 끊겨도 이 행으로 이어서 마치고, 같은 키의 재요청에 답한다.
 *
 * <p>상태는 이 행을 잠근 트랜잭션에서만 바꾼다. 주문이나 결제도 잠그면 주문, 결제, 이 행 순서다. 장부 반영은 결제와
 * 이 행을, 결과 모름의 기록과 조회 준비는 이 행만 잠근다.
 */
@Entity
@Table(name = "customer_cancels",
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_customer_cancels_request", columnNames = {"orderNo", "requestKey"}),
                @UniqueConstraint(name = "uk_customer_cancels_in_flight", columnNames = "inFlightOrderNo")})
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class CustomerCancel {

    /** 요청이 스스로 정산할 시간. 이보다 오래 SETTLING 이면 배치가 잇는다. */
    static final Duration FIRST_RETRY_AFTER = Duration.ofMinutes(1);
    private static final Duration MAX_RETRY_DELAY = Duration.ofHours(1);
    /** PG 사유의 상한(토스 cancelReason). 표식까지 합친 길이다. */
    private static final int PG_REASON_MAX = 200;
    /** 행에 남기는 고객 사유의 상한. 장부 이력(500자)에 거래키까지 들어간다. */
    private static final int REASON_MAX = 400;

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

    private Long paymentId;

    private Integer cancelSeq;

    /** PG 사유 끝에 붙인 표식. 조회 결과가 이 취소의 것임을 아는 근거다. */
    @Column(length = 40)
    private String marker;

    @Column(length = REASON_MAX)
    private String cancelReason;

    private Instant leaseUntil;

    /** 줄 취소가 주문에 세운 진행 표식의 시각. */
    private Instant claimedAt;

    /** {@code SENDING}, {@code OUTCOME_UNKNOWN} 일 때만 주문번호. 유니크다. */
    @Column(length = 64)
    private String inFlightOrderNo;

    /** 처음 결과를 모르게 된 까닭. 조회 실패는 {@code lastError} 에 적어 덮어쓰지 않는다. */
    @Column(length = 100)
    private String unknownReason;

    @Column(length = 200)
    private String pgTransactionKey;

    /** {@code SETTLING} 이 된 시각. */
    private Instant settlingAt;

    @Column(length = 100)
    private String resolvedBy;

    @Column(length = 500)
    private String resolveReason;

    private Instant resolvedAt;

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
        cancel.settlingAt = cancel.createdAt;
        cancel.nextRetryAt = cancel.createdAt.plus(FIRST_RETRY_AFTER);
        return cancel;
    }

    /** PG 에 보내기 직전의 행(ADR-099). */
    static CustomerCancel sending(String orderNo, CancelTx.Plan plan, long paymentId, int cancelSeq, String reason,
                                  Duration lease) {
        CustomerCancel cancel = settling(orderNo, plan);
        cancel.status = CustomerCancelStatus.SENDING;
        cancel.settlingAt = null;
        cancel.paymentId = paymentId;
        cancel.cancelSeq = cancelSeq;
        cancel.marker = "[CC-" + UUID.randomUUID().toString().replace("-", "") + "]";
        cancel.cancelReason = cut(reason, REASON_MAX);
        cancel.claimedAt = plan.claimedAt();
        cancel.inFlightOrderNo = orderNo;
        cancel.leaseUntil = cancel.createdAt.plus(lease);
        cancel.nextRetryAt = cancel.leaseUntil;
        return cancel;
    }

    /** PG 에 보낼 사유. 토스 상한 안에서 고객의 사유를 먼저 자르고 표식을 끝에 붙인다. */
    String reasonForPg() {
        if (cancelReason == null || cancelReason.isBlank()) {
            return marker;
        }
        return cut(cancelReason, PG_REASON_MAX - marker.length() - 1) + " " + marker;
    }

    private static String cut(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        // 서로게이트 쌍을 가르지 않는다
        return value.substring(0, Character.isHighSurrogate(value.charAt(max - 1)) ? max - 1 : max);
    }

    /** 결과를 모르게 됐다. 처음 까닭만 남긴다. */
    void unknown(String why) {
        this.status = CustomerCancelStatus.OUTCOME_UNKNOWN;
        this.unknownReason = cut(why, 100);
        this.lastError = unknownReason;
        this.retryCount = 0;
        this.nextRetryAt = AppClock.now().plus(FIRST_RETRY_AFTER);
    }

    /** 장부에는 아직 없지만 PG 가 이 취소의 금액을 환불했다고 답했다. 고객에게 「확인 중」으로 답하지 않는다. */
    boolean refundConfirmed() {
        return CancelNotRecordedException.CODE.equals(unknownReason);
    }

    void pgTransactionKey(String transactionKey) {
        this.pgTransactionKey = transactionKey;
    }

    /** 카드 환불이 확정돼 장부에 반영됐다. 정산의 재시도는 새로 센다. */
    void refunded(String transactionKey) {
        this.status = CustomerCancelStatus.SETTLING;
        this.inFlightOrderNo = null;
        this.pgTransactionKey = transactionKey;
        this.settlingAt = AppClock.now();
        this.retryCount = 0;
        this.lastError = null;
        this.nextRetryAt = settlingAt.plus(FIRST_RETRY_AFTER);
    }

    void notCanceled() {
        this.status = CustomerCancelStatus.NOT_CANCELED;
        this.inFlightOrderNo = null;
    }

    void resolvedBy(String admin, String reason) {
        this.resolvedBy = admin;
        this.resolveReason = reason;
        this.resolvedAt = AppClock.now();
    }

    /** 다음 조회 시각. 1분에서 1시간까지 늘리되 유예가 끝나는 시각을 넘겨 미루지 않는다. */
    void scheduleLookup(Instant graceEnd) {
        retryCount++;
        Instant now = AppClock.now();
        Instant next = now.plus(backoff(retryCount));
        Instant justAfterGrace = graceEnd.plusMillis(1);
        this.nextRetryAt = now.isBefore(justAfterGrace) && next.isAfter(justAfterGrace) ? justAfterGrace : next;
    }

    boolean lookupDue(boolean byRequest) {
        return (byRequest && retryCount == 0) || !nextRetryAt.isAfter(AppClock.now());
    }

    void lookupResult(String kind) {
        this.lastError = cut(kind, 100);
    }

    private static Duration backoff(int attempt) {
        Duration delay = FIRST_RETRY_AFTER.multipliedBy(1L << Math.min(attempt - 1, 6));
        return delay.compareTo(MAX_RETRY_DELAY) > 0 ? MAX_RETRY_DELAY : delay;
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
        nextRetryAt = AppClock.now().plus(backoff(retryCount));
        lastError = cut(errorKind, 100);
    }

    void close(String admin, String reason, Long unrecoveredEarn) {
        this.status = CustomerCancelStatus.CLOSED_BY_OPERATOR;
        this.inFlightOrderNo = null;
        this.closedBy = admin;
        this.closeReason = reason;
        this.closedAt = AppClock.now();
        this.unrecoveredEarn = unrecoveredEarn;
    }
}
