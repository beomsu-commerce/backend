package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.inventory.InventoryException;
import com.beomsu.becommerce.order.idempotency.IdempotencyException;
import com.beomsu.becommerce.payment.CancelNotRecordedException;
import com.beomsu.becommerce.payment.CustomerCancelHook;
import com.beomsu.becommerce.payment.PaymentException;
import com.beomsu.becommerce.payment.PaymentService;
import com.beomsu.becommerce.shared.DeadlockRetry;
import com.beomsu.becommerce.shared.DomainException;
import com.beomsu.becommerce.shared.Money;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * 주문 취소 오케스트레이션 애플리케이션 서비스 — order 모듈의 취소 진입점.
 *
 * <p>환불은 <b>포인트 우선</b>으로 배분한다({@link RefundAllocator}). 포인트 몫은 point 모듈에,
 * 카드 몫은 payment 모듈에 위임한다. 카드 취소가 발행하는 {@code PaymentCanceledEvent}를 receipt·
 * ledger가 구독해 현금영수증 연쇄취소·원장 역분개가 자동으로 이어진다.
 *
 * <p>전액 취소일 때만 재고를 복원하고 주문을 CANCELED로 전이한다. 부분취소는 금액 단위라 수량 단위
 * 재고에 매핑되지 않으므로 재고를 복원하지 않고 주문 상태도 PAID로 유지한다.
 *
 * <p>카드 몫이 있으면 PG 에 보내기 전에 행을 남긴다. 결과를 모르면 그 행을 PG 조회로 확정한다({@link CancelLookup},
 * ADR-099).
 *
 * <p><b>취소 사가</b>: {@code cancel}은 계획({@link CancelTx#plan}, tx) → 카드 취소(PG 호출, <b>tx 밖</b>)
 * → 정산({@link CancelTx#settle}, tx) 3단계다. 승인 경로({@code CheckoutService})와 같은 구조로,
 * 느린 PG가 주문·포인트·월렛·재고 행을 잠근 채 DB 커넥션을 붙잡지 않게 한다. 그래서 이 클래스에는
 * 클래스 레벨 {@code @Transactional}을 두지 않는다.
 */
@Service
public class CancelService {

    private static final Logger log = LoggerFactory.getLogger(CancelService.class);

    /**
     * 정산을 다시 하는 실패: 교착과 버전 충돌. 잠금 대기 초과는 Hibernate 가 {@link CannotAcquireLockException} 이 아니라
     * 그 상위 타입으로 옮긴다. 기다린 시간이 길어 다시 하지 않고 배치에 넘긴다(ADR-098).
     */
    private static final Predicate<RuntimeException> SETTLE_RETRYABLE =
            e -> e instanceof CannotAcquireLockException || e instanceof OptimisticLockingFailureException;

    /** 보내지 않았거나 PG 가 거절을 확정한 실패. 이때만 보내기 전 행을 지운다(ADR-099). */
    private static final Set<String> NOT_SENT =
            Set.of("CANCEL_CIRCUIT_OPEN", "CANCEL_CONNECT_FAILED", "CANCEL_NOT_RETRYABLE");

    /** 조회가 이만큼 이어서 실패하면 회차를 멈춘다. PG 가 넓게 장애일 때 쌓인 건수만큼 두드리지 않는다. */
    private static final int MAX_LOOKUP_FAILURES = 3;

    private final CancelTx cancelTx;
    private final CancelLookup lookup;
    private final PaymentService paymentService;
    private final MeterRegistry meterRegistry;
    /** 줄 취소로 쿠폰 문턱이 깨질 때 할인을 유지할지 회수할지(ADR-089). 기본은 유지. */
    private final LineCancelCalculator.BelowMinimumPolicy belowMinimumPolicy;

    CancelService(CancelTx cancelTx, PaymentService paymentService, MeterRegistry meterRegistry) {
        this(cancelTx, paymentService, meterRegistry, "keep");
    }

    @Autowired
    CancelService(CancelTx cancelTx, PaymentService paymentService, MeterRegistry meterRegistry,
                  @Value("${app.coupon.below-minimum-on-line-cancel:keep}") String belowMinimumPolicy) {
        this.cancelTx = cancelTx;
        this.lookup = new CancelLookup(cancelTx, paymentService);
        this.paymentService = paymentService;
        this.meterRegistry = meterRegistry;
        this.belowMinimumPolicy = LineCancelCalculator.BelowMinimumPolicy.valueOf(
                belowMinimumPolicy.trim().toUpperCase(java.util.Locale.ROOT));
    }

    /**
     * 주문 취소(전액/부분).
     *
     * <p>Phase 1에서 소유권·상태·금액을 검증하고 환불 배분을 확정한다. Phase 2에서 카드 몫만 PG로
     * 취소하고, Phase 3에서 포인트·월렛 환불과 적립 회수·재고 복원을 마친다. 카드 몫이 장부에 반영될 때
     * 「정산할 취소」가 함께 남아, Phase 3 전에 끊겨도 새 취소를 내지 않고 이어서 마친다(ADR-098).
     *
     * @param idempotencyKey 고객이 보낸 멱등키. 같은 키의 재요청은 처음 취소의 결과를 받는다
     * @throws CancelPendingException 카드는 환불됐고 정산이 남음(202)
     */
    public CancelResult cancel(String orderNo, long cancelAmount, String reason, long authenticatedUserId,
                               String idempotencyKey) {
        if (cancelAmount <= 0) {
            throw new OrderException("INVALID_REQUEST", "취소 금액은 0보다 커야 합니다: " + cancelAmount);
        }
        return run(orderNo, authenticatedUserId, reason,
                CancelRequestRef.ofAmount(idempotencyKey, cancelAmount),
                () -> cancelTx.plan(orderNo, cancelAmount, authenticatedUserId));
    }

    /**
     * 주문의 한 줄(상품)을 취소한다. 쿠폰 주문의 부분 취소는 이 길만 쓴다(ADR-089).
     *
     * <p>환불액은 그 줄의 안분 후 결제액이다. 쿠폰 문턱이 깨지면 설정에 따라 할인을 유지하거나 회수한다.
     * 마지막 남은 줄이면 주문 전체 취소가 된다. 나머지는 금액 단위 취소와 같은 3단계 사가다.
     */
    public CancelResult cancelLine(String orderNo, long orderItemId, String reason, long authenticatedUserId,
                                   String idempotencyKey) {
        return run(orderNo, authenticatedUserId, reason,
                CancelRequestRef.ofLine(idempotencyKey, orderItemId),
                () -> cancelTx.planLine(orderNo, orderItemId, authenticatedUserId, belowMinimumPolicy));
    }

    /** 정산이 남은 취소를 이어서 마친다. 배치가 부른다. */
    public void settleOverdue(int limit) {
        for (CancelTx.Due due : cancelTx.due(limit)) {
            try {
                finish(due.orderNo(), due.id());
            } catch (RuntimeException e) {
                log.warn("취소 정산을 마치지 못함 cancelId={} orderNo={} kind={}", due.id(), due.orderNo(), kind(e), e);
            }
        }
    }

    /** 결과를 모르는 취소를 하나씩 조회해 확정하고, 환불됐으면 정산까지 마친다. 배치가 부른다. */
    public void checkUnknownOutcomes(int limit) {
        int failures = 0;
        for (long cancelId : cancelTx.dueUnknown(limit)) {
            try {
                CancelLookup.Result result = lookup.check(cancelId, false);
                if (result.checked() == CancelLookup.Checked.CIRCUIT_OPEN) {
                    log.warn("PG 조회 서킷이 열려 이번 회차를 끝냄");
                    return;
                }
                if (result.checked() == CancelLookup.Checked.LOOKUP_FAILED) {
                    if (++failures >= MAX_LOOKUP_FAILURES) {
                        log.warn("PG 조회가 이어서 실패해 이번 회차를 멈춤 failures={}", failures);
                        return;
                    }
                    continue;
                }
                failures = 0;
                if (result.checked() == CancelLookup.Checked.REFUNDED) {
                    finish(result.orderNo(), cancelId);
                }
            } catch (RuntimeException e) {
                log.warn("결과를 모르는 취소를 확정하지 못함 cancelId={} kind={}", cancelId, kind(e), e);
            }
        }
    }

    /** 사람의 「환불됨」(ADR-099). 정산을 마치지 못해도 확정은 남고 배치가 잇는다. */
    void confirmRefunded(long cancelId, String orderNo, String transactionKey, String admin, String reason) {
        lookup.confirmRefunded(cancelId, transactionKey, admin, reason);
        try {
            finish(orderNo, cancelId);
        } catch (RuntimeException e) {
            log.warn("확정한 취소의 정산이 남음 cancelId={} orderNo={} kind={}", cancelId, orderNo, kind(e), e);
        }
    }

    void confirmNotRefunded(long cancelId, Long confirmedPgBalance, String admin, String reason) {
        lookup.confirmNotRefunded(cancelId, confirmedPgBalance, admin, reason);
    }

    private CancelResult run(String orderNo, long userId, String reason, CancelRequestRef ref,
                             Supplier<CancelTx.Plan> planner) {
        CancelTx.Prior prior = cancelTx.findPrior(orderNo, userId, ref.requestKey());
        if (prior.own() != null) {
            return answer(prior.own(), ref);
        }
        if (prior.settlingId() != null) {
            // 다른 키의 요청이다. 새 취소로 보지 않고 앞 취소를 마쳐 본 뒤 거절한다
            try {
                finish(orderNo, prior.settlingId());
            } catch (RuntimeException e) {
                log.warn("앞 취소의 정산을 마치지 못함 cancelId={} orderNo={} kind={}", prior.settlingId(), orderNo, kind(e), e);
            }
            throw new OrderException("CANCEL_IN_PROGRESS",
                    "같은 주문의 앞 취소를 마무리하고 있어 이번 요청은 처리하지 않았습니다. 주문을 다시 조회해 주세요.");
        }

        CancelTx.Plan plan = null;
        Sending sending = new Sending();
        try {
            plan = planner.get().forRequest(ref);
            if (plan.alloc().fromCard() == 0) {
                return settle(orderNo, plan);
            }
            paymentService.cancelByOrderNo(orderNo, Money.krw(plan.alloc().fromCard()), reason,
                    hook(orderNo, plan, reason, sending));
        } catch (RuntimeException e) {
            // 내 행을 남긴 뒤의 실패는 첫 전송의 실패다. 다시 온 요청의 답과 섞지 않는다(ADR-099)
            if (sending.cancelId != null) {
                return sendFailed(orderNo, ref, sending.cancelId, e);
            }
            // 처리권을 넘겨받은 요청은 앞 요청이 늦게 반영한 뒤에 거절될 수 있다. 내 키의 행이 있으면 그 행으로 답한다
            Optional<CustomerCancel> own = recordedAfter(orderNo, ref, e);
            if (own.isPresent()) {
                releaseClaim(orderNo, plan);
                return answer(own.get(), ref);
            }
            if (e instanceof CancelRejectedException) {
                releaseClaim(orderNo, plan);
            }
            throw e;
        }

        // 여기부터 카드 환불은 확정이다. 오류로 답하면 고객이 다시 누른다
        try {
            return settle(orderNo, plan);
        } catch (RuntimeException e) {
            // 행을 찾지 못해도 202 다. 행은 SETTLING 으로 남아 배치가 집는다
            try {
                cancelTx.findRecorded(orderNo, ref.requestKey()).ifPresent(row -> noteFailure(row.getId(), e));
            } catch (RuntimeException lookup) {
                log.warn("정산이 남은 취소를 조회하지 못함 orderNo={} kind={}", orderNo, kind(lookup), lookup);
            }
            throw pending(orderNo, e);
        }
    }

    /**
     * 보내기 전 행을 남긴 뒤의 실패. 확실히 보내지 않았으면 행을 지우고, 나머지는 결과 모름으로 남긴다. 방금 결과를 모르게
     * 된 요청이 스스로 PG 를 조회하지 않는다.
     */
    private CancelResult sendFailed(String orderNo, CancelRequestRef ref, long cancelId, RuntimeException failure) {
        String code = kind(failure);
        if (NOT_SENT.contains(code)) {
            try {
                cancelTx.discardSending(orderNo, cancelId);
            } catch (RuntimeException e) {
                log.warn("보내지 않은 취소의 행을 지우지 못함 cancelId={}. 임대가 지나면 조회가 닫는다", cancelId, e);
            }
            throw failure;
        }
        try {
            cancelTx.markUnknown(cancelId, code, failure instanceof CancelNotRecordedException unrecorded
                    ? unrecorded.pgTransactionKey() : null);
        } catch (RuntimeException e) {
            log.warn("결과 모름을 적지 못함 cancelId={}. 임대가 지나면 조회가 확정한다", cancelId, e);
        }
        CustomerCancel row = recordedAfter(orderNo, ref, failure).orElse(null);
        if (row != null && !row.getStatus().unresolved() && row.getStatus() != CustomerCancelStatus.NOT_CANCELED) {
            // 반영이 실제로는 커밋됐거나 그사이 확정됐다
            return answer(row, ref);
        }
        if (failure instanceof CancelNotRecordedException) {
            throw pending(orderNo, failure);
        }
        // 행이 결과 모름으로 남으면 고객의 답은 까닭과 상관없이 하나다. 까닭은 행에만 남는다
        log.warn("고객 취소의 결과를 모름 orderNo={} cancelId={} kind={}", orderNo, cancelId, code, failure);
        throw checking();
    }

    /** 환불이 확정된 답(202)과 섞이지 않게 「확인 중」이라고만 답한다(ADR-099). */
    private static PaymentException checking() {
        return new PaymentException("CANCEL_OUTCOME_UNKNOWN",
                "환불됐는지 확인 중입니다. 아직 환불된 것이 아닐 수 있습니다. 새로 취소하지 말고 잠시 뒤 주문을 조회해 주세요.");
    }

    /** 같은 키의 요청이 다시 왔고 결과가 정해지지 않았다. 배치와 같은 조회를 한 번 한다. 취소는 다시 보내지 않는다. */
    private CancelResult checkAgain(CustomerCancel recorded, CancelRequestRef ref) {
        try {
            lookup.check(recorded.getId(), true);
        } catch (RuntimeException e) {
            log.warn("다시 온 요청의 조회를 마치지 못함 cancelId={} kind={}", recorded.getId(), kind(e), e);
        }
        // 보내기 전에 실패한 첫 요청이 그사이 행을 지웠을 수 있다
        CustomerCancel row = cancelTx.findRecorded(recorded.getOrderNo(), ref.requestKey())
                .orElseThrow(CancelService::checking);
        if (!row.getStatus().unresolved()) {
            return answer(row, ref);
        }
        // PG 가 취소했다고 답했던 것은 「환불됨, 처리 중」이다
        if (row.refundConfirmed()) {
            throw new CancelPendingException(false);
        }
        throw checking();
    }

    /** 같은 키의 행이 이미 있는 요청의 답. */
    private CancelResult answer(CustomerCancel recorded, CancelRequestRef ref) {
        if (!ref.sameContent(recorded)) {
            throw new IdempotencyException("IDEMPOTENCY_KEY_REUSED", "같은 멱등키로 다른 내용을 요청했습니다.");
        }
        return switch (recorded.getStatus()) {
            case SETTLED -> recorded.result();
            case CLOSED_BY_OPERATOR -> throw CancelTx.closedByOperator();
            case SETTLING -> {
                try {
                    yield finish(recorded.getOrderNo(), recorded.getId());
                } catch (RuntimeException e) {
                    throw pending(recorded.getOrderNo(), e);
                }
            }
            case NOT_CANCELED -> throw new OrderException("CANCEL_NOT_PERFORMED",
                    "이 취소는 환불되지 않았습니다. 새 요청으로 다시 취소해 주세요.");
            case SENDING, OUTCOME_UNKNOWN -> checkAgain(recorded, ref);
        };
    }

    /** 정산을 마치지 못한 요청의 답. 그사이 사람이 마감했으면 그 답을 그대로 낸다. */
    private OrderException pending(String orderNo, RuntimeException e) {
        if (e instanceof OrderException order && "CANCEL_CLOSED_BY_OPERATOR".equals(order.code())) {
            return order;
        }
        log.warn("카드 환불 뒤 정산이 남음 orderNo={} kind={}", orderNo, kind(e), e);
        meterRegistry.counter("cancel.settlement.pending").increment();
        // 도메인 규칙이 거절한 정산은 다시 해도 같다
        return new CancelPendingException(e instanceof OrderException || e instanceof InventoryException);
    }

    private CancelResult finish(String orderNo, long cancelId) {
        try {
            return DeadlockRetry.run(() -> cancelTx.resume(orderNo, cancelId), SETTLE_RETRYABLE, this::countSettleRetry);
        } catch (RuntimeException e) {
            noteFailure(cancelId, e);
            throw e;
        }
    }

    /** 롤백되면 같은 계획으로 정산만 다시 한다. PG 취소와 장부 반영은 이미 커밋돼 있다. */
    private CancelResult settle(String orderNo, CancelTx.Plan plan) {
        return DeadlockRetry.run(() -> cancelTx.settle(orderNo, plan), SETTLE_RETRYABLE, this::countSettleRetry);
    }

    private void countSettleRetry() {
        meterRegistry.counter("cancel.deadlock.retry", "step", "settle").increment();
    }

    /** 첫 전송이 남긴 행. */
    private static final class Sending {
        private Long cancelId;
    }

    private CustomerCancelHook hook(String orderNo, CancelTx.Plan plan, String reason, Sending sending) {
        return new CustomerCancelHook() {
            @Override
            public SendSlip beforeSend(Long paymentId, int cancelSeq) {
                cancelTx.checkBeforeSend(orderNo, plan, cancelSeq);
                CancelTx.Sent sent = cancelTx.recordSending(orderNo, plan, paymentId, cancelSeq, reason);
                sending.cancelId = sent.cancelId();
                return new SendSlip(sent.pgReason(), sent.leaseUntil());
            }

            @Override
            public void applied(String transactionKey) {
                cancelTx.recordApplied(sending.cancelId, transactionKey);
            }
        };
    }

    /** 실패한 뒤 내 키의 행을 찾는다. 이 조회마저 실패하면 원래 실패를 던진다. */
    private Optional<CustomerCancel> recordedAfter(String orderNo, CancelRequestRef ref, RuntimeException failure) {
        try {
            return cancelTx.findRecorded(orderNo, ref.requestKey());
        } catch (RuntimeException lookup) {
            failure.addSuppressed(lookup);
            throw failure;
        }
    }

    /** 실패를 적는 일이 원래 답을 가리지 않는다. 적지 못해도 행은 SETTLING 으로 남아 배치가 다시 집는다. */
    private void noteFailure(long cancelId, RuntimeException cause) {
        try {
            cancelTx.noteFailure(cancelId, kind(cause));
        } catch (RuntimeException e) {
            log.warn("취소 정산의 실패를 적지 못함 cancelId={}", cancelId, e);
        }
    }

    private void releaseClaim(String orderNo, CancelTx.Plan plan) {
        if (plan == null || plan.claimedAt() == null) {
            return;
        }
        try {
            cancelTx.releaseClaim(orderNo, plan.claimedAt());
        } catch (RuntimeException e) {
            log.warn("줄 취소 진행 표식을 풀지 못함 orderNo={}. 임대가 지나면 풀린다", orderNo, e);
        }
    }

    /** 마지막 오류의 종류. 메시지는 남기지 않는다. */
    private static String kind(RuntimeException e) {
        return e instanceof DomainException domain ? domain.code() : e.getClass().getSimpleName();
    }
}
