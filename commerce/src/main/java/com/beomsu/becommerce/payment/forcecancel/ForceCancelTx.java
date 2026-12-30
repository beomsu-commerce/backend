package com.beomsu.becommerce.payment.forcecancel;

import com.beomsu.becommerce.payment.PaymentException;
import com.beomsu.becommerce.payment.PaymentForceCanceledEvent;
import com.beomsu.becommerce.payment.PaymentStatus;
import com.beomsu.becommerce.payment.internal.Payment;
import com.beomsu.becommerce.payment.internal.PaymentCancelTx;
import com.beomsu.becommerce.payment.internal.PaymentRepository;
import com.beomsu.becommerce.shared.AppClock;
import com.beomsu.becommerce.shared.Money;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * 강제 취소의 짧은 트랜잭션들(ADR-095). PG 호출은 여기서 하지 않는다.
 *
 * <p>잠금 순서는 항상 요청 → 결제다. 각 트랜잭션의 첫 읽기는 요청의 잠금 읽기다.
 */
@Component
class ForceCancelTx {

    private static final Logger log = LoggerFactory.getLogger(ForceCancelTx.class);

    static final Duration LEASE = Duration.ofMinutes(3);
    private static final Duration MIN_MISSING_GRACE = Duration.ofMinutes(5);
    /** 수동 확정의 취소 시각이 승인 시각보다 앞설 수 있는 폭(PG 와의 시계 차이). */
    private static final Duration PG_CLOCK_SKEW = Duration.ofMinutes(1);

    private final ForceCancelRequestRepository repository;
    private final PaymentRepository paymentRepository;
    private final PaymentCancelTx cancelTx;
    private final ApplicationEventPublisher events;
    private final Duration missingGrace;
    private final Duration recheckInterval;

    ForceCancelTx(ForceCancelRequestRepository repository, PaymentRepository paymentRepository,
                  PaymentCancelTx cancelTx, ApplicationEventPublisher events,
                  @Value("${app.force-cancel.missing-grace:30m}") Duration missingGrace,
                  @Value("${app.force-cancel.recheck-interval:1m}") Duration recheckInterval) {
        this.repository = repository;
        this.paymentRepository = paymentRepository;
        this.cancelTx = cancelTx;
        this.events = events;
        this.missingGrace = missingGrace.compareTo(MIN_MISSING_GRACE) < 0 ? MIN_MISSING_GRACE : missingGrace;
        this.recheckInterval = recheckInterval;
    }

    /** 승인이 커밋한 것. {@code ledgerBalance} 는 PG 의 남은 금액과 비교할 장부 잔액이다. */
    record Execution(long requestId, int executionNo, String paymentKey, String provider, long amount,
                     long ledgerBalance, String reason, Instant leaseUntil) {
    }

    /** PG 성공을 반영한 결과. */
    enum Applied { APPLIED, ALREADY_EXECUTED, CANNOT_APPLY }

    record ApplyResult(Applied applied, ForceCancelView view) {
    }

    /** 결과를 조회할 대상. */
    record Probe(long requestId, String paymentKey, String provider, String marker, long amount) {
    }

    @Transactional
    public Execution start(long requestId, String approver) {
        ForceCancelRequest req = lock(requestId);
        req.approve(approver, AppClock.now(), LEASE);
        Payment payment = lockPayment(req.getPaymentId());
        if (payment.getStatus() == PaymentStatus.CANCELED) {
            throw new PaymentException("PAYMENT_ALREADY_SETTLED", "이미 전액 취소된 결제입니다.");
        }
        payment.validateCancelable(Money.krw(req.getCancelAmount()));
        if (payment.getActiveForceCancelId() != null) {
            throw new PaymentException("CANCEL_IN_PROGRESS", "이 결제의 다른 강제취소가 진행 중입니다.");
        }
        payment.claimForceCancel(requestId);
        return new Execution(requestId, req.getExecutionNo(), payment.getPaymentKey(), payment.getPgProvider(),
                req.getCancelAmount(), payment.getBalanceAmount(), req.reasonForPg(), req.getLeaseUntil());
    }

    /**
     * PG 성공 반영(ADR-095 5번). 원 호출의 늦은 성공은 EXECUTING · OUTCOME_UNKNOWN · FAILED 모두에서 받는다.
     */
    @Transactional
    public ApplyResult applySuccess(long requestId, String transactionKey, Instant canceledAt) {
        ForceCancelRequest req = lock(requestId);
        Payment payment = lockPayment(req.getPaymentId());
        if (req.getStatus() == ForceCancelStatus.EXECUTED) {
            return new ApplyResult(Applied.ALREADY_EXECUTED, ForceCancelView.of(req));
        }
        if (!req.isUnresolved() && req.getStatus() != ForceCancelStatus.FAILED) {
            log.error("보낸 적 없는 상태의 강제취소에 PG 성공이 도착 requestId={} status={}", requestId, req.getStatus());
            return new ApplyResult(Applied.CANNOT_APPLY, ForceCancelView.of(req));
        }
        if (!canApply(payment, req.getCancelAmount())) {
            // 반영한 것으로 치지 않는다
            log.error("PG 는 취소했으나 장부에 반영할 수 없음 requestId={} paymentId={} balance={} amount={}",
                    requestId, payment.getId(), payment.getBalanceAmount(), req.getCancelAmount());
            req.markUnknown("PG 는 취소했으나 장부 잔액이 모자라 반영하지 못했습니다. 대사가 필요합니다.");
            req.checkAgainAt(AppClock.now().plus(recheckInterval));
            if (payment.getActiveForceCancelId() == null) {
                payment.claimForceCancel(requestId);
            }
            return new ApplyResult(Applied.CANNOT_APPLY, ForceCancelView.of(req));
        }
        if (req.getStatus() == ForceCancelStatus.FAILED) {
            log.error("실패로 닫은 강제취소에 PG 성공이 늦게 도착 requestId={} paymentId={}", requestId, payment.getId());
        }
        apply(req, payment, transactionKey, canceledAt);
        return new ApplyResult(Applied.APPLIED, ForceCancelView.of(req));
    }

    /** 보내지 않았음이 확실하다. 같은 실행이 아직 EXECUTING 일 때만 되돌린다. */
    @Transactional
    public void recordNotSent(long requestId, int executionNo, String why) {
        ForceCancelRequest req = lock(requestId);
        if (!isCurrent(req, executionNo)) {
            return;
        }
        req.returnToRequested(why);
        lockPayment(req.getPaymentId()).releaseForceCancel(requestId);
    }

    @Transactional
    public void recordFailed(long requestId, int executionNo, String why) {
        ForceCancelRequest req = lock(requestId);
        if (!isCurrent(req, executionNo)) {
            return;
        }
        req.markFailed(why);
        lockPayment(req.getPaymentId()).releaseForceCancel(requestId);
    }

    @Transactional
    public void recordUnknown(long requestId, int executionNo, String why) {
        ForceCancelRequest req = lock(requestId);
        if (isCurrent(req, executionNo)) {
            req.markUnknown(why);
        }
    }

    /** 임대가 지난 EXECUTING 은 OUTCOME_UNKNOWN 으로 옮기고, 조회할 대상을 돌려준다. */
    @Transactional
    public Optional<Probe> prepareCheck(long requestId) {
        ForceCancelRequest req = lock(requestId);
        Instant now = AppClock.now();
        if (req.getStatus() == ForceCancelStatus.EXECUTING && req.getLeaseUntil().isBefore(now)) {
            req.markUnknown("승인 처리가 결과를 남기지 못했습니다. PG 조회로 확인합니다.");
        }
        if (req.getStatus() != ForceCancelStatus.OUTCOME_UNKNOWN) {
            return Optional.empty();
        }
        req.checkAgainAt(now.plus(recheckInterval));
        Payment payment = paymentRepository.findById(req.getPaymentId()).orElseThrow();
        return Optional.of(new Probe(requestId, payment.getPaymentKey(), payment.getPgProvider(), req.marker(),
                req.getCancelAmount()));
    }

    /** 유예가 지난 뒤 보낸 조회에 취소가 없고 PG 의 남은 금액이 장부와 같으면 FAILED 로 닫는다. */
    @Transactional
    public boolean closeMissing(long requestId, long pgBalance, Instant queriedAt) {
        ForceCancelRequest req = lock(requestId);
        Payment payment = lockPayment(req.getPaymentId());
        if (req.getStatus() != ForceCancelStatus.OUTCOME_UNKNOWN || !queriedAt.isAfter(missingDeadline(req))
                || payment.getBalanceAmount() != pgBalance) {
            return false;
        }
        req.markFailed("PG에 취소 기록이 없습니다(유예 뒤 조회). 다시 하려면 새로 요청하세요.");
        payment.releaseForceCancel(requestId);
        return true;
    }

    /**
     * 수동 확정(ADR-095 7번). 조회로 끝나지 않는 건을 운영자가 PG 화면을 보고 닫는다.
     *
     * @param canceled true 면 PG 거래키와 취소 시각을 받아 장부에 반영하고, false 면 FAILED
     */
    @Transactional
    public ForceCancelView resolve(long requestId, String resolver, boolean canceled, String note,
                                   String transactionKey, Instant canceledAt) {
        ForceCancelRequest req = lock(requestId);
        Payment payment = lockPayment(req.getPaymentId());
        if (!req.isUnresolved() || !AppClock.now().isAfter(missingDeadline(req))) {
            throw new PaymentException("INVALID_STATE_TRANSITION",
                    "임대와 유예가 모두 지난 실행 중 · 결과 모름 건만 확정할 수 있습니다: " + req.getStatus());
        }
        if (resolver.equals(req.getApprovedBy())) {
            throw new PaymentException("MAKER_CHECKER_VIOLATION", "승인한 사람은 결과를 확정할 수 없습니다.");
        }
        // approvedAt 은 승인할 때마다 바뀐다. 이번 실행이 보낸 취소는 그보다 앞설 수 없다
        if (canceled && canceledAt.isBefore(req.getApprovedAt().minus(PG_CLOCK_SKEW))) {
            throw new PaymentException("INVALID_RESOLUTION", "취소 시각이 강제취소 승인 시각보다 앞섭니다.");
        }
        req.recordResolution(resolver, note);
        if (!canceled) {
            req.markFailed("운영자 확정: PG에서 취소되지 않았습니다.");
            payment.releaseForceCancel(requestId);
            return ForceCancelView.of(req);
        }
        if (repository.existsByPgTransactionKey(transactionKey) || payment.getHistories().stream()
                .anyMatch(h -> h.getReason() != null
                        && h.getReason().endsWith(PaymentCancelTx.PG_KEY_MARK + transactionKey))) {
            throw new PaymentException("DUPLICATE_REQUEST", "이미 이력에 있는 PG 거래키입니다.");
        }
        if (!canApply(payment, req.getCancelAmount())) {
            throw new PaymentException("CANCEL_STATE_MISMATCH",
                    "장부 잔액이 모자라 반영할 수 없습니다. 대사로 장부를 정정한 뒤 확정하세요.");
        }
        apply(req, payment, transactionKey, canceledAt);
        return ForceCancelView.of(req);
    }

    private void apply(ForceCancelRequest req, Payment payment, String transactionKey, Instant canceledAt) {
        payment.releaseForceCancel(req.getId());
        req.markExecuted(transactionKey);
        cancelTx.applyForce(payment, Money.krw(req.getCancelAmount()),
                req.getReason() == null ? "강제취소" : req.getReason(), transactionKey, canceledAt);
        // 바로 끝난 경우 · 복구 조회 · 수동 확정이 모두 여기를 지난다. 늦게 온 중복 성공은 오지 않는다
        events.publishEvent(new PaymentForceCanceledEvent(
                req.getId(), payment.getOrderNo(), payment.getId(), req.getCancelAmount()));
    }

    private static boolean canApply(Payment payment, long amount) {
        return PaymentCancelTx.CANCELABLE.contains(payment.getStatus()) && amount <= payment.getBalanceAmount();
    }

    private static boolean isCurrent(ForceCancelRequest req, int executionNo) {
        return req.getStatus() == ForceCancelStatus.EXECUTING && req.getExecutionNo() == executionNo;
    }

    private Instant missingDeadline(ForceCancelRequest req) {
        return req.getLeaseUntil().plus(missingGrace);
    }

    private ForceCancelRequest lock(long requestId) {
        return repository.findByIdForUpdate(requestId)
                .orElseThrow(() -> new PaymentException("FORCE_CANCEL_NOT_FOUND",
                        "강제취소 요청을 찾을 수 없습니다: " + requestId));
    }

    private Payment lockPayment(long paymentId) {
        Payment payment = paymentRepository.findById(paymentId)
                .orElseThrow(() -> new PaymentException("PAYMENT_NOT_FOUND", "결제를 찾을 수 없습니다: " + paymentId));
        paymentRepository.lockForUpdate(payment);
        return payment;
    }
}
