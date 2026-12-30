package com.beomsu.becommerce.payment.forcecancel;

import com.beomsu.becommerce.payment.internal.CancelFailures;
import com.beomsu.becommerce.payment.internal.PaymentRepository;
import com.beomsu.becommerce.payment.PaymentException;
import com.beomsu.becommerce.payment.pg.PgCancelCommand;
import com.beomsu.becommerce.payment.pg.PgCancelInquiry;
import com.beomsu.becommerce.payment.pg.PgCancelResult;
import com.beomsu.becommerce.payment.pg.PgClient;
import com.beomsu.becommerce.shared.AppClock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;

/**
 * 강제취소 maker-checker 운영 서비스 — 요청(maker)·승인(checker)·거부·수동 확정·조회.
 *
 * <p>운영이 분쟁·오류 정정으로 결제를 강제 취소할 때, 한 사람이 단독으로 실행하지 못하도록 요청과 승인을
 * 분리한다. 승인은 {@link ForceCancelTx} 의 짧은 트랜잭션 둘 사이에서 PG 를 한 번 부른다. 결과를 모르면 다시
 * 보내지 않고 {@link ForceCancelRecovery} 가 조회로만 확정한다(ADR-095).
 */
@Service
public class ForceCancelService {

    private static final Logger log = LoggerFactory.getLogger(ForceCancelService.class);

    /** 취소 타임아웃에 더하는 여유. */
    private static final Duration SEND_MARGIN = Duration.ofSeconds(10);

    /** 요청 사유 열({@code force_cancel_requests.reason})의 길이. MySQL 처럼 코드 포인트로 센다. */
    private static final int REASON_MAX = 300;

    /**
     * 토스 문서의 {@code cancels[].transactionKey} 최대 길이. 이력 사유 열(500자)에는 요청 사유(최대 300자),
     * 구분 문구, 거래키가 함께 들어간다.
     */
    private static final int PG_TRANSACTION_KEY_MAX = 64;

    private final ForceCancelRequestRepository repository;
    private final PaymentRepository paymentRepository;
    private final ForceCancelTx tx;
    private final PgClient pgClient;
    /** 남은 임대가 이보다 길 때만 보낸다(연결 타임아웃 + 읽기 타임아웃 + 여유). */
    private final Duration sendBudget;

    ForceCancelService(ForceCancelRequestRepository repository, PaymentRepository paymentRepository,
                       ForceCancelTx tx, PgClient pgClient,
                       @Value("${payment.toss.connect-timeout:2s}") Duration connectTimeout,
                       @Value("${payment.toss.read-timeout:60s}") Duration readTimeout) {
        this.repository = repository;
        this.paymentRepository = paymentRepository;
        this.tx = tx;
        this.pgClient = pgClient;
        this.sendBudget = connectTimeout.plus(readTimeout).plus(SEND_MARGIN);
    }

    /**
     * 강제취소 요청 생성(maker). 결제 존재, 취소액(>0), 사유 길이만 검증하고, 실제 취소는 하지 않는다.
     * 승인 대기(REQUESTED) 결재 레코드만 남긴다.
     */
    @Transactional
    public ForceCancelView request(long paymentId, long cancelAmount, String reason, String requester) {
        if (cancelAmount <= 0) {
            throw new PaymentException("INVALID_CANCEL_AMOUNT",
                    "취소 금액은 0보다 커야 합니다: " + cancelAmount);
        }
        if (reason != null && reason.codePointCount(0, reason.length()) > REASON_MAX) {
            throw new PaymentException("INVALID_CANCEL_REASON", "취소 사유는 %d자까지입니다.".formatted(REASON_MAX));
        }
        paymentRepository.findById(paymentId)
                .orElseThrow(() -> new PaymentException("PAYMENT_NOT_FOUND",
                        "결제를 찾을 수 없습니다: " + paymentId));
        ForceCancelRequest saved = repository.save(
                ForceCancelRequest.request(paymentId, cancelAmount, reason, requester));
        return ForceCancelView.of(saved);
    }

    /**
     * 승인(checker) = 실행. 승인 커밋 → PG 1회 → 결과 커밋의 세 단계다(ADR-095 2번).
     *
     * <p>성공이 아니면 {@link PaymentException} 을 던진다. 바깥 트랜잭션이 있으면 승인이 커밋되지 않은 채 PG 에
     * 나가므로 호출 자체를 거절한다.
     */
    @Transactional(propagation = Propagation.NEVER)
    public ForceCancelView approve(long requestId, String approver) {
        ForceCancelTx.Execution execution = tx.start(requestId, approver);

        PgCancelInquiry inquiry;
        try {
            inquiry = pgClient.lookupCancellation(execution.paymentKey(), execution.provider());
        } catch (RuntimeException e) {
            log.warn("강제취소 전 PG 조회 실패 requestId={} cause={}", requestId, e.getClass().getSimpleName());
            inquiry = PgCancelInquiry.unknown();
        }
        if (inquiry.kind() == PgCancelInquiry.Kind.CANCEL_UNSUPPORTED) {
            throw notSent(execution, "CANCEL_CONNECT_FAILED",
                    "이 PG는 취소를 지원하지 않아 보내지 않았습니다. 다시 승인해도 결과가 같습니다.");
        }
        if (inquiry.kind() != PgCancelInquiry.Kind.FOUND) {
            throw notSent(execution, "CANCEL_CONNECT_FAILED", "보내기 전 PG 조회에 실패해 취소를 보내지 않았습니다.");
        }
        if (inquiry.balanceAmount() != execution.ledgerBalance()) {
            throw notSent(execution, "CANCEL_STATE_MISMATCH",
                    "PG의 남은 금액(%d)이 장부 잔액(%d)과 달라 보내지 않았습니다."
                            .formatted(inquiry.balanceAmount(), execution.ledgerBalance()));
        }
        if (Duration.between(AppClock.now(), execution.leaseUntil()).compareTo(sendBudget) <= 0) {
            throw notSent(execution, "CANCEL_CONNECT_FAILED", "남은 처리 시간이 모자라 취소를 보내지 않았습니다.");
        }

        PgCancelResult result;
        try {
            result = pgClient.cancel(PgCancelCommand.forceCancel(execution.paymentKey(), execution.amount(),
                    execution.reason(), execution.provider(), requestId));
        } catch (RuntimeException e) {
            PaymentException failure = CancelFailures.classify(e);
            switch (failure.code()) {
                case "CANCEL_CIRCUIT_OPEN", "CANCEL_CONNECT_FAILED" ->
                        record(requestId, () -> tx.recordNotSent(requestId, execution.executionNo(), failure.getMessage()));
                case "CANCEL_NOT_RETRYABLE" ->
                        record(requestId, () -> tx.recordFailed(requestId, execution.executionNo(), failure.getMessage()));
                default ->
                        record(requestId, () -> tx.recordUnknown(requestId, execution.executionNo(), failure.getMessage()));
            }
            throw failure;
        }
        if (result.alreadyCanceled()) {
            String why = "다른 취소로 이미 전액 취소된 결제입니다.";
            record(requestId, () -> tx.recordFailed(requestId, execution.executionNo(), why));
            throw new PaymentException("CANCEL_NOT_RETRYABLE", why);
        }
        if (result.canceledAmount() == null || result.canceledAmount() != execution.amount()) {
            // 무엇이 취소됐는지 이 응답으로는 알 수 없다. 조회가 표식으로 확정한다(ADR-096)
            log.error("강제취소 PG 응답의 금액이 요청과 다름 requestId={} amount={} pgAmount={}",
                    requestId, execution.amount(), result.canceledAmount());
            String why = "PG 응답의 취소 금액이 요청과 다르거나 없습니다. 다시 승인하지 마세요.";
            record(requestId, () -> tx.recordUnknown(requestId, execution.executionNo(), why));
            throw new PaymentException("CANCEL_OUTCOME_UNKNOWN", why);
        }
        ForceCancelTx.ApplyResult applied;
        try {
            applied = tx.applySuccess(requestId, result.transactionKey(), AppClock.now());
        } catch (RuntimeException e) {
            // 요청은 EXECUTING 으로 남고 복구가 조회로 확정한다
            log.error("강제취소 PG 성공 뒤 결과 커밋 실패 requestId={}", requestId, e);
            throw new PaymentException("CANCEL_OUTCOME_UNKNOWN", "PG는 취소했으나 결과를 저장하지 못했습니다. 다시 승인하지 마세요.");
        }
        if (applied.applied() == ForceCancelTx.Applied.CANNOT_APPLY) {
            throw new PaymentException("CANCEL_OUTCOME_UNKNOWN", "PG는 취소했으나 장부에 반영하지 못했습니다. 다시 승인하지 마세요.");
        }
        return applied.view();
    }

    /** 거부(checker) — REQUESTED → REJECTED. 실제 취소는 실행하지 않는다. */
    @Transactional
    public ForceCancelView reject(long requestId, String approver) {
        ForceCancelRequest req = repository.findByIdForUpdate(requestId)
                .orElseThrow(() -> new PaymentException("FORCE_CANCEL_NOT_FOUND",
                        "강제취소 요청을 찾을 수 없습니다: " + requestId));
        req.reject(approver);
        repository.saveAndFlush(req);
        return ForceCancelView.of(req);
    }

    /** 수동 확정. 근거는 필수이고, "취소됨"이면 PG 거래키와 취소 시각이 필요하다. */
    public ForceCancelView resolve(long requestId, String resolver, Boolean canceled, String note,
                                   String pgTransactionKey, Instant canceledAt) {
        if (canceled == null || note == null || note.isBlank()) {
            throw new PaymentException("INVALID_RESOLUTION", "취소 여부와 근거를 입력해야 합니다.");
        }
        if (canceled && (pgTransactionKey == null || pgTransactionKey.isBlank() || pgTransactionKey.strip().length() > PG_TRANSACTION_KEY_MAX
                || canceledAt == null || canceledAt.isAfter(AppClock.now()))) {
            throw new PaymentException("INVALID_RESOLUTION",
                    "취소됨으로 확정하려면 PG 거래키(최대 %d자)와 지난 시각의 취소 시각이 필요합니다."
                            .formatted(PG_TRANSACTION_KEY_MAX));
        }
        return tx.resolve(requestId, resolver, canceled, note,
                canceled ? pgTransactionKey.strip() : null, canceledAt);
    }

    private PaymentException notSent(ForceCancelTx.Execution execution, String code, String message) {
        record(execution.requestId(),
                () -> tx.recordNotSent(execution.requestId(), execution.executionNo(), message));
        return new PaymentException(code, message);
    }

    /** 결과 기록이 실패해도 원래 분류를 그대로 알린다. 요청은 EXECUTING 으로 남아 복구가 본다. */
    private void record(long requestId, Runnable write) {
        try {
            write.run();
        } catch (RuntimeException e) {
            log.error("강제취소 결과 기록 실패 requestId={}", requestId, e);
        }
    }

    /** 상태별 강제취소 요청 페이지(운영 관측용). */
    @Transactional(readOnly = true)
    public Page<ForceCancelView> list(ForceCancelStatus status, Pageable pageable) {
        return repository.findByStatus(status, pageable)
                .map(ForceCancelView::of);
    }
}
