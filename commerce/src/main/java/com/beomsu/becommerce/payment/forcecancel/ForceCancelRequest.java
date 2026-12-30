package com.beomsu.becommerce.payment.forcecancel;

import com.beomsu.becommerce.payment.PaymentException;
import com.beomsu.becommerce.shared.AppClock;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * 강제취소 요청 — 운영이 결제를 강제로 취소할 때 거치는 maker-checker(2인 승인) 결재 레코드.
 *
 * <p>한 사람이 단독으로 남의 결제를 취소하지 못하도록, 요청자(maker)와 승인자(checker)를 강제로
 * 분리한다. {@link #approve}가 승인자와 요청자가 같으면 {@code MAKER_CHECKER_VIOLATION}으로
 * 거절하는 것이 이 분리를 강제하는 핵심 가드다. 승인이 통과해야 비로소 실제 결제 취소가 실행된다.
 * 요청·승인·거부·수동 확정은 모두 감사 로그로도 남는다(컨트롤러에서 principal 기록).
 */
@Entity
@Table(name = "force_cancel_requests")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ForceCancelRequest {

    private static final int PG_REASON_MAX = 200;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private long paymentId;

    /** 취소 요청 금액(전액/부분). */
    @Column(nullable = false)
    private long cancelAmount;

    @Column(length = 300)
    private String reason;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private ForceCancelStatus status;

    /** 요청자(maker) — principal명. */
    @Column(nullable = false, length = 100)
    private String requestedBy;

    /** 승인/거부자(checker) — principal명. 미해결이면 null. */
    @Column(length = 100)
    private String approvedBy;

    @Column(nullable = false)
    private Instant requestedAt;

    /** 종료(EXECUTED · REJECTED · FAILED)된 시각. 미해결이면 null. */
    private Instant resolvedAt;

    /** 승인할 때마다 1 늘어난다. 앞 실행의 늦은 실패를 거른다. */
    @Column(nullable = false)
    private int executionNo;

    /** 지금 실행의 승인 시각. */
    private Instant approvedAt;

    /** 이 시각까지는 승인 요청이 PG 호출을 쥐고 있다. */
    private Instant leaseUntil;

    /** 결과를 다시 조회할 시각. */
    private Instant nextCheckAt;

    /** PG 취소 사유 끝에 붙는 표식의 임의 값. 한 번 만들면 계속 쓴다. */
    @Column(length = 16)
    private String markerToken;

    @Column(length = 300)
    private String failureReason;

    @Column(length = 200)
    private String pgTransactionKey;

    /** 수동 확정한 사람과 근거. */
    @Column(length = 100)
    private String resolvedBy;

    @Column(length = 500)
    private String resolveNote;

    @Version
    private long version;

    @Column(nullable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    private ForceCancelRequest(long paymentId, long cancelAmount, String reason, String requester) {
        Instant now = AppClock.now();
        this.paymentId = paymentId;
        this.cancelAmount = cancelAmount;
        this.reason = reason;
        this.requestedBy = requester;
        this.status = ForceCancelStatus.REQUESTED;
        this.requestedAt = now;
        this.createdAt = now;
        this.updatedAt = now;
    }

    /** 강제취소 요청 생성 — REQUESTED 상태. 아직 아무것도 취소되지 않는다(승인 대기). */
    public static ForceCancelRequest request(long paymentId, long cancelAmount, String reason, String requester) {
        return new ForceCancelRequest(paymentId, cancelAmount, reason, requester);
    }

    /**
     * 승인(checker) — REQUESTED → EXECUTING. PG 호출은 이 전이가 커밋된 뒤에 한다.
     *
     * <p>가드 두 겹: ① 이미 처리된 요청이면 상태 전이 거절, ② <b>승인자가 요청자와 같으면
     * {@code MAKER_CHECKER_VIOLATION}</b>으로 거절해 요청자≠승인자를 강제한다.
     */
    public void approve(String approver, Instant now, Duration lease) {
        requireRequested();
        if (approver != null && approver.equals(requestedBy)) {
            throw new PaymentException("MAKER_CHECKER_VIOLATION",
                    "요청자는 자신의 강제취소를 승인할 수 없습니다.");
        }
        this.status = ForceCancelStatus.EXECUTING;
        this.approvedBy = approver;
        this.approvedAt = now;
        this.leaseUntil = now.plus(lease);
        this.executionNo++;
        this.failureReason = null;
        this.nextCheckAt = null;
        if (markerToken == null) {
            this.markerToken = UUID.randomUUID().toString().substring(0, 8);
        }
        this.updatedAt = now;
    }

    /** 거부(checker) — REQUESTED → REJECTED. 상태 가드만 둔다(거부는 실행이 없으므로). */
    public void reject(String approver) {
        requireRequested();
        this.status = ForceCancelStatus.REJECTED;
        this.approvedBy = approver;
        Instant now = AppClock.now();
        this.resolvedAt = now;
        this.updatedAt = now;
    }

    /** 보내지 않았음이 확실하다 — 다시 승인할 수 있게 되돌린다. */
    void returnToRequested(String why) {
        this.status = ForceCancelStatus.REQUESTED;
        this.approvedBy = null;
        this.approvedAt = null;
        this.leaseUntil = null;
        this.nextCheckAt = null;
        this.failureReason = cut(why, 300);
        this.updatedAt = AppClock.now();
    }

    void markFailed(String why) {
        finish(ForceCancelStatus.FAILED);
        this.failureReason = cut(why, 300);
    }

    void markUnknown(String why) {
        this.status = ForceCancelStatus.OUTCOME_UNKNOWN;
        this.resolvedAt = null;
        this.failureReason = cut(why, 300);
        this.nextCheckAt = AppClock.now();
        this.updatedAt = this.nextCheckAt;
    }

    void markExecuted(String transactionKey) {
        finish(ForceCancelStatus.EXECUTED);
        this.failureReason = null;
        this.pgTransactionKey = cut(transactionKey, 200);
    }

    void recordResolution(String resolver, String note) {
        this.resolvedBy = resolver;
        this.resolveNote = cut(note, 500);
        this.updatedAt = AppClock.now();
    }

    void checkAgainAt(Instant at) {
        this.nextCheckAt = at;
    }

    /** 결과를 아직 확정하지 못한 상태인지. */
    boolean isUnresolved() {
        return status == ForceCancelStatus.EXECUTING || status == ForceCancelStatus.OUTCOME_UNKNOWN;
    }

    String marker() {
        return "[FC-" + id + "-" + markerToken + "]";
    }

    /** PG 에 보낼 사유. 토스 상한(200자) 안에서 사유를 먼저 자르고 표식을 끝에 붙인다. */
    String reasonForPg() {
        String marker = marker();
        return cut(reason == null ? "" : reason, PG_REASON_MAX - marker.length()) + marker;
    }

    private static String cut(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        int end = Character.isHighSurrogate(value.charAt(max - 1)) ? max - 1 : max;
        return value.substring(0, end);
    }

    private void finish(ForceCancelStatus terminal) {
        Instant now = AppClock.now();
        this.status = terminal;
        this.resolvedAt = now;
        this.nextCheckAt = null;
        this.updatedAt = now;
    }

    private void requireRequested() {
        if (this.status != ForceCancelStatus.REQUESTED) {
            throw new PaymentException("INVALID_STATE_TRANSITION",
                    "이미 처리된 강제취소 요청입니다: " + this.status);
        }
    }
}
