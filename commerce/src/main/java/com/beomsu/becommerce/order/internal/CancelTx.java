package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.shared.AppClock;

import com.beomsu.becommerce.order.OrderCouponSubsidyChangedEvent;
import com.beomsu.becommerce.order.catalog.StockDeductionService;
import com.beomsu.becommerce.order.internal.RefundAllocator.RefundAllocation;
import com.beomsu.becommerce.payment.CustomerCancelHook;
import com.beomsu.becommerce.payment.PaymentService;
import com.beomsu.becommerce.point.PointService;
import com.beomsu.becommerce.shared.Money;
import com.beomsu.becommerce.wallet.WalletService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 취소 사가의 <b>트랜잭션 경계</b> — 계획(Phase 1)과 정산(Phase 3)을 각각 짧은 트랜잭션으로 담는다.
 * 그 사이의 카드 취소(Phase 2)는 {@link CancelService}가 트랜잭션 밖에서 payment 모듈에 위임한다.
 *
 * <p>승인 경로의 {@code CheckoutTx}와 같은 구조다. 외부 PG 호출이 트랜잭션 안에 있으면 느린 PG가
 * 주문·포인트·월렛·재고 행을 잠근 채 DB 커넥션을 붙잡아, 폭주 시 풀이 마른다.
 *
 * <p><b>환불을 Phase 3에 모은 이유</b> — 포인트·월렛 환불을 PG 호출 전에 하면, PG가 실패해 재시도할 때
 * 잔여 환불 가능액이 이미 줄어 있어 <b>배분이 달라진다</b>(포인트 몫이 카드 몫으로 밀린다). 계획 단계를
 * 읽기 전용으로 두면 몇 번을 재시도해도 같은 배분이 나오고, PG 멱등키가 같은 금액으로 유지된다.
 */
@Component
class CancelTx {

    private static final Logger log = LoggerFactory.getLogger(CancelTx.class);

    /** PG 에 보내는 요청의 임대. PG 시간 제한보다 넉넉해야 보낸다(ADR-099). */
    static final Duration SEND_LEASE = Duration.ofMinutes(3);
    /** 유예의 하한. 강제 취소와 같다(ADR-095). */
    private static final Duration MIN_MISSING_GRACE = Duration.ofMinutes(5);

    /** 임대가 끝난 뒤 이만큼 지나야 「환불되지 않음」으로 닫거나 사람이 확정한다. */
    @Value("${app.cancel.missing-grace:30m}")
    private Duration missingGrace = Duration.ofMinutes(30);

    private final OrderRepository orderRepository;
    private final PaymentService paymentService;
    private final PointService pointService;
    private final WalletService walletService;
    private final StockDeductionService stockDeductionService;
    private final ApplicationEventPublisher events;
    private final OrderClosure closure;
    private final CustomerCancelRepository customerCancels;

    CancelTx(OrderRepository orderRepository, PaymentService paymentService, PointService pointService,
             WalletService walletService, StockDeductionService stockDeductionService,
             ApplicationEventPublisher events, OrderClosure closure, CustomerCancelRepository customerCancels) {
        this.orderRepository = orderRepository;
        this.paymentService = paymentService;
        this.pointService = pointService;
        this.walletService = walletService;
        this.stockDeductionService = stockDeductionService;
        this.events = events;
        this.closure = closure;
        this.customerCancels = customerCancels;
    }

    /**
     * 취소 계획 — Phase 2·3이 쓸 확정 정보. 재시도해도 같은 값이 나오도록 상태를 바꾸지 않고 계산한다.
     *
     * @param orderItemId 줄 단위 취소면 그 줄, 금액 단위 취소면 null
     * @param line        줄 단위 취소의 계산 결과, 금액 단위 취소면 null
     */
    /** 줄 취소 진행 표식의 임대 시간. 카드 취소 응답을 기다리는 시간보다 넉넉하게 둔다. */
    static final java.time.Duration LINE_CANCEL_LEASE = java.time.Duration.ofMinutes(5);

    /**
     * @param rowsSeen  계획 때 이 주문의 취소 행 수
     * @param cancelSeq 계획 때의 다음 고객 취소 순번
     * @param claimedAt 줄 취소가 세운 진행 표식의 시각, 금액 취소면 null
     * @param request   요청의 식별. 서비스가 고객의 멱등키로 바꿔 넣는다
     */
    record Plan(long userId, RefundAllocation alloc, boolean fully, Long orderItemId,
                LineCancelCalculator.Outcome line, LineCancelCalculator.BelowMinimumPolicy policy,
                long rowsSeen, int cancelSeq, Instant claimedAt, CancelRequestRef request) {

        Plan forRequest(CancelRequestRef ref) {
            return new Plan(userId, alloc, fully, orderItemId, line, policy, rowsSeen, cancelSeq, claimedAt, ref);
        }
    }

    /** 같은 키의 행({@code own}), 없으면 정산이 남은 다른 취소({@code settlingId}). */
    record Prior(CustomerCancel own, Long settlingId) {
    }

    /** 배치가 이어서 마칠 행. */
    record Due(long id, String orderNo) {
    }

    /** 다시 온 요청인지 본다(ADR-098). 무엇보다 먼저 주문의 소유자인지 확인한다. */
    @Transactional(readOnly = true)
    public Prior findPrior(String orderNo, long authenticatedUserId, String requestKey) {
        orderRepository.findByOrderNo(orderNo)
                .orElseThrow(() -> OrderException.orderNotFound(orderNo))
                .verifyOwner(authenticatedUserId);
        CustomerCancel own = customerCancels.findByOrderNoAndRequestKey(orderNo, requestKey).orElse(null);
        return new Prior(own, own != null ? null : customerCancels.findSettlingId(orderNo).orElse(null));
    }

    @Transactional(readOnly = true)
    public Optional<CustomerCancel> findRecorded(String orderNo, String requestKey) {
        return customerCancels.findByOrderNoAndRequestKey(orderNo, requestKey);
    }

    /**
     * Phase 1 — 계획(짧은 tx, 읽기 전용). 소유권·상태·금액을 검증하고 환불 배분을 계산한다.
     * 상태를 바꾸지 않으므로 재시도에 안전하다.
     */
    @Transactional(readOnly = true)
    public Plan plan(String orderNo, long cancelAmount, long authenticatedUserId) {
        if (cancelAmount <= 0) {
            throw new OrderException("INVALID_REQUEST", "취소 금액은 0보다 커야 합니다: " + cancelAmount);
        }
        Order order = orderRepository.findByOrderNo(orderNo)
                .orElseThrow(() -> OrderException.orderNotFound(orderNo));

        // 소유권 검증 — 남의 주문을 취소·환불받는 것(IDOR)을 막는다. 그 무엇보다 먼저.
        order.verifyOwner(authenticatedUserId);
        // 행 수를 잔액보다 먼저 읽는다. 그 뒤에 반영된 취소는 PG에 보내기 전의 확인에서 행 수로 걸린다
        long rowsSeen = customerCancels.countByOrderNo(orderNo);
        rejectWhileSettling(orderNo);

        if (order.getStatus() != OrderStatus.PAID) {
            throw new OrderException("INVALID_STATE_TRANSITION", "결제 완료 주문만 취소할 수 있습니다.");
        }
        int cancelSeq = paymentService.nextCustomerCancelSeq(orderNo);

        // 잔여 결제분 — 이미 환불된 몫을 제외한 포인트·월렛·카드 잔액.
        long paidByPoint = pointService.refundableAmount(orderNo);
        long paidByWallet = walletService.refundableAmount(orderNo);
        long paidByCard = paymentService.cardBalance(orderNo);

        RefundAllocation alloc;
        try {
            alloc = RefundAllocator.allocate(cancelAmount, paidByPoint, paidByWallet, paidByCard);
        } catch (IllegalArgumentException e) {
            throw new OrderException("CANCEL_AMOUNT_EXCEEDED", e.getMessage());
        }
        boolean fully = (cancelAmount == paidByPoint + paidByWallet + paidByCard);
        if (!fully && (order.hasCoupon() || order.hasCanceledLine())) {
            // 금액 단위 부분 취소는 어느 줄을 돌려주는지 모른다. 쿠폰 주문에서는 줄마다 할인과 부담 주체가 달라
            // 금액만으로는 환불액도 정산에서 뺄 몫도 정할 수 없다. 줄 취소가 섞인 주문도 남은 줄과 잔액이 어긋난다.
            throw new OrderException("LINE_CANCEL_ONLY",
                    "쿠폰을 쓴 주문이나 일부 상품을 취소한 주문은 상품 단위로 취소해 주세요.");
        }
        return new Plan(order.getUserId(), alloc, fully, null, null, null, rowsSeen, cancelSeq, null,
                CancelRequestRef.ofAmount(UUID.randomUUID().toString(), cancelAmount));
    }

    /**
     * 줄 단위 취소의 계획(짧은 tx, 읽기 전용). 환불액은 그 줄에 주문 시점에 안분해 둔 할인을 뺀 금액이고,
     * 쿠폰 문턱이 깨질 때의 처리는 {@code policy} 를 따른다({@link LineCancelCalculator}).
     *
     * <p>남은 줄이 낸 금액의 합과 결제 수단별 잔액의 합이 다르면 거절한다. 같은 주문에 다른 취소가 끼어들었거나
     * 금액 단위 부분 취소가 섞여, 줄 기준 계산이 실제로 남은 돈과 맞지 않는다는 뜻이다.
     */
    @Transactional
    public Plan planLine(String orderNo, long orderItemId, long authenticatedUserId,
                         LineCancelCalculator.BelowMinimumPolicy policy) {
        Order order = orderRepository.findByOrderNo(orderNo)
                .orElseThrow(() -> OrderException.orderNotFound(orderNo));
        order.verifyOwner(authenticatedUserId);
        long rowsSeen = customerCancels.countByOrderNo(orderNo);
        rejectWhileSettling(orderNo);
        if (order.getStatus() != OrderStatus.PAID) {
            throw new OrderException("INVALID_STATE_TRANSITION", "결제 완료 주문만 취소할 수 있습니다.");
        }
        int cancelSeq = paymentService.nextCustomerCancelSeq(orderNo);
        LineCancelCalculator.Outcome outcome = order.previewLineCancel(orderItemId, policy);

        long paidByPoint = pointService.refundableAmount(orderNo);
        long paidByWallet = walletService.refundableAmount(orderNo);
        long paidByCard = paymentService.cardBalance(orderNo);
        long refundable = paidByPoint + paidByWallet + paidByCard;
        if (refundable != order.remainingPaid()) {
            throw new OrderException("CANCEL_STATE_MISMATCH",
                    "남은 상품 금액(%d)과 환불 가능 잔액(%d)이 맞지 않습니다. 잠시 뒤 다시 시도해 주세요."
                            .formatted(order.remainingPaid(), refundable));
        }
        RefundAllocation alloc = RefundAllocator.allocate(outcome.refund(), paidByPoint, paidByWallet, paidByCard);
        // 카드 취소(Phase 2) 전에 주문 단위로 줄 취소를 하나로 줄 세운다. 표식을 세운 쪽만 카드 취소로 간다.
        // 임대가 지나 넘겨받은 경우 앞 요청의 카드 취소가 이미 나갔다면 위 잔액 대조가 먼저 멈춘다.
        // DB 의 정밀도로 자른다. 거절할 때 내가 세운 표식인지 이 값으로 가린다
        Instant claimedAt = AppClock.now().truncatedTo(ChronoUnit.MICROS);
        order.claimLineCancel(claimedAt, LINE_CANCEL_LEASE);
        orderRepository.saveAndFlush(order);
        return new Plan(order.getUserId(), alloc, outcome.lastLine(), orderItemId, outcome, policy,
                rowsSeen, cancelSeq, claimedAt, CancelRequestRef.ofLine(UUID.randomUUID().toString(), orderItemId));
    }

    /** 정산이 남았거나 카드 환불 여부가 정해지지 않은 취소가 있으면 새 취소를 받지 않는다(ADR-098, ADR-099). */
    private void rejectWhileSettling(String orderNo) {
        if (customerCancels.findSettlingId(orderNo).isPresent()) {
            throw new CancelRejectedException("CANCEL_IN_PROGRESS",
                    "같은 주문의 앞 취소를 마무리하는 중입니다. 잠시 뒤 주문을 다시 조회해 주세요.");
        }
        if (customerCancels.existsByInFlightOrderNo(orderNo)) {
            throw new CancelRejectedException("CANCEL_IN_PROGRESS",
                    "같은 주문의 앞 취소가 환불됐는지 확인 중입니다. 새로 취소하지 말고 잠시 뒤 주문을 조회해 주세요.");
        }
    }

    /**
     * PG에 보내도 되는지 본다(ADR-098). 결제의 순번을 읽는 트랜잭션에 참여한다.
     *
     * <p>{@code cancelSeq} 는 부른 쪽이 <b>먼저</b> 읽어 정한 순번이고 여기서 다시 읽지 않는다. 그 뒤에 취소 행을 읽으므로,
     * 행이 보이지 않았으면 순번은 앞 취소가 반영되기 전의 값이라 PG 멱등키가 같다.
     */
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
    public void checkBeforeSend(String orderNo, Plan plan, int cancelSeq) {
        if (customerCancels.findIdByRequest(orderNo, plan.request().requestKey()).isPresent()) {
            throw new CancelRejectedException("CANCEL_IN_PROGRESS", "같은 요청의 취소가 이미 반영됐습니다. 주문을 다시 조회해 주세요.");
        }
        rejectWhileSettling(orderNo);
        if (customerCancels.countByOrderNo(orderNo) != plan.rowsSeen() || cancelSeq != plan.cancelSeq()) {
            throw new CancelRejectedException("CANCEL_STATE_MISMATCH",
                    "같은 주문의 다른 취소가 먼저 끝났습니다. 주문을 다시 조회해 주세요.");
        }
    }

    /** PG 에 보내기 직전에 남긴 행. */
    record Sent(long cancelId, String pgReason, Instant leaseUntil) {
    }

    /**
     * PG 에 보내기 직전의 행을 남긴다(ADR-099). 순번을 읽은 트랜잭션에 참여한다. 같은 주문이나 같은 키의 행이 먼저
     * 들어갔으면 PG 에 보내기 전에 거절한다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Sent recordSending(String orderNo, Plan plan, long paymentId, int cancelSeq, String reason) {
        CustomerCancel row;
        try {
            row = customerCancels.saveAndFlush(
                    CustomerCancel.sending(orderNo, plan, paymentId, cancelSeq, reason, SEND_LEASE));
        } catch (DataIntegrityViolationException | PessimisticLockingFailureException e) {
            log.warn("보내기 전 행을 넣지 못함 orderNo={} kind={}", orderNo, e.getClass().getSimpleName());
            throw new CancelRejectedException("CANCEL_IN_PROGRESS",
                    "같은 주문의 다른 취소가 진행 중입니다. 잠시 뒤 주문을 다시 조회해 주세요.");
        }
        return new Sent(row.getId(), row.reasonForPg(), row.getLeaseUntil());
    }

    /**
     * 장부 반영 트랜잭션에 참여해 행을 「정산할 취소」로 바꾼다. 실패하면 PG 환불이 장부에서 빠지므로 행을 바꾸는 일만 한다.
     * 환불되지 않았다고 닫거나 사람이 마감한 행에 늦게 온 성공도 받는다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordApplied(long cancelId, String transactionKey) {
        CustomerCancel row = customerCancels.findByIdForUpdate(cancelId)
                .orElseThrow(() -> new IllegalStateException("취소 행이 없습니다: " + cancelId));
        CustomerCancelStatus status = row.getStatus();
        if (status == CustomerCancelStatus.SETTLING || status == CustomerCancelStatus.SETTLED) {
            throw new IllegalStateException("이미 반영한 취소 행입니다: " + cancelId);
        }
        if (!status.unresolved()) {
            log.error("닫은 고객 취소의 환불이 늦게 확인됨 cancelId={} orderNo={} status={}", cancelId, row.getOrderNo(), status);
        }
        row.refunded(transactionKey);
        customerCancels.saveAndFlush(row);
    }

    /** 보내지 않았거나 PG 가 거절을 확정한 취소의 행을 지운다. {@code SENDING} 일 때만 지운다. */
    @Transactional
    public void discardSending(String orderNo, long cancelId) {
        Order order = lockOrder(orderNo);
        customerCancels.findByIdForUpdate(cancelId)
                .filter(row -> row.getStatus() == CustomerCancelStatus.SENDING)
                .ifPresent(row -> {
                    releaseClaimOf(order, row);
                    customerCancels.delete(row);
                    customerCancels.flush();
                });
    }

    /** 첫 전송의 결과를 모른다. 거래키는 PG 가 취소했다고 답한 경우에만 있다. */
    @Transactional
    public void markUnknown(long cancelId, String why, String transactionKey) {
        customerCancels.findByIdForUpdate(cancelId)
                .filter(row -> row.getStatus().unresolved())
                .ifPresent(row -> {
                    if (row.getStatus() == CustomerCancelStatus.SENDING) {
                        row.unknown(why);
                    }
                    if (transactionKey != null) {
                        row.pgTransactionKey(transactionKey);
                    }
                    customerCancels.saveAndFlush(row);
                });
    }

    /** PG 를 조회해 확정할 취소. */
    record Probe(long cancelId, String orderNo, long paymentId, String marker, String pgTransactionKey,
                 long cardAmount) {
        static Probe of(CustomerCancel row) {
            return new Probe(row.getId(), row.getOrderNo(), row.getPaymentId(), row.getMarker(),
                    row.getPgTransactionKey(), row.getPlanCard());
        }
    }

    @Transactional(readOnly = true)
    public List<Long> dueUnknown(int limit) {
        return customerCancels.findUnresolvedDue(AppClock.now(), PageRequest.of(0, limit));
    }

    /**
     * 임대가 지난 {@code SENDING} 은 결과 모름으로 옮기고 다음 조회 시각을 먼저 민 뒤, 조회할 대상을 돌려준다. 다음 조회
     * 시각 전이면 비어 있다. 여러 서버가 같은 행을 겹쳐 조회하지 않고, 고객의 재요청이 PG 를 두드리지 않는다.
     *
     * @param byRequest 고객의 재요청이면 아직 한 번도 조회하지 않은 행은 바로 조회한다
     */
    @Transactional
    public Optional<Probe> prepareLookup(long cancelId, boolean byRequest) {
        CustomerCancel row = customerCancels.findByIdForUpdate(cancelId).orElse(null);
        if (row == null || !row.lookupDue(byRequest)) {
            return Optional.empty();
        }
        if (row.getStatus() == CustomerCancelStatus.SENDING && !row.getLeaseUntil().isAfter(AppClock.now())) {
            row.unknown("NO_RESULT");
        }
        if (row.getStatus() != CustomerCancelStatus.OUTCOME_UNKNOWN) {
            return Optional.empty();
        }
        row.scheduleLookup(graceEnd(row));
        customerCancels.saveAndFlush(row);
        return Optional.of(Probe.of(row));
    }

    @Transactional
    public void noteLookup(long cancelId, String kind) {
        customerCancels.findByIdForUpdate(cancelId)
                .filter(row -> row.getStatus() == CustomerCancelStatus.OUTCOME_UNKNOWN)
                .ifPresent(row -> {
                    row.lookupResult(kind);
                    customerCancels.saveAndFlush(row);
                });
    }

    /** 조회에서 이 취소의 환불을 찾았다. 잠금 순서는 주문, 결제, 취소 행이다. */
    @Transactional
    public boolean confirmLookedUp(Probe probe, String transactionKey, Instant canceledAt) {
        lockOrder(probe.orderNo());
        paymentService.lockCardBalance(probe.paymentId());
        CustomerCancel row = customerCancels.findByIdForUpdate(probe.cancelId()).orElse(null);
        return row != null && row.getStatus() == CustomerCancelStatus.OUTCOME_UNKNOWN
                && applyToLedger(row, transactionKey, canceledAt);
    }

    /**
     * 조회에 이 취소가 없다. 유예가 지난 뒤 보낸 조회이고 PG 의 남은 금액이 장부와 같을 때만 환불되지 않음으로 닫는다.
     * PG 가 취소했다고 답했던 취소는 닫지 않는다.
     */
    @Transactional
    public boolean closeNotCanceled(Probe probe, long pgBalance, Instant queriedAt) {
        Order order = lockOrder(probe.orderNo());
        long ledgerBalance = paymentService.lockCardBalance(probe.paymentId());
        CustomerCancel row = customerCancels.findByIdForUpdate(probe.cancelId()).orElse(null);
        if (row == null || row.getStatus() != CustomerCancelStatus.OUTCOME_UNKNOWN || row.getPgTransactionKey() != null
                || !queriedAt.isAfter(graceEnd(row)) || ledgerBalance != pgBalance) {
            return false;
        }
        releaseClaimOf(order, row);
        row.notCanceled();
        customerCancels.saveAndFlush(row);
        return true;
    }

    /** 사람이 확정할 수 있는 행인지 본다. 「환불됨」은 환불되지 않음으로 닫은 행에도 허용한다. */
    @Transactional(readOnly = true)
    public Probe confirmTarget(long cancelId, boolean refunded) {
        CustomerCancel row = customerCancels.findById(cancelId)
                .orElseThrow(() -> CustomerCancelAdminService.notFound(cancelId));
        requireConfirmable(row, refunded);
        return Probe.of(row);
    }

    @Transactional
    public void resolveRefunded(Probe probe, String transactionKey, Instant canceledAt, String admin, String reason) {
        lockOrder(probe.orderNo());
        paymentService.lockCardBalance(probe.paymentId());
        CustomerCancel row = customerCancels.findByIdForUpdate(probe.cancelId()).orElseThrow();
        requireConfirmable(row, true);
        if (!applyToLedger(row, transactionKey, canceledAt)) {
            throw new OrderException("CANCEL_STATE_MISMATCH",
                    "장부에 반영할 수 없습니다. 순번이 이미 쓰였거나 잔액이 맞지 않습니다. 대사로 넘기고 마감하세요.");
        }
        row.resolvedBy(admin, reason);
        customerCancels.saveAndFlush(row);
    }

    /** @param confirmedPgBalance PG 의 남은 금액이 장부와 다를 때 사람이 확인하고 다시 보낸 값 */
    @Transactional
    public void resolveNotRefunded(Probe probe, long pgBalance, Long confirmedPgBalance, String admin, String reason) {
        Order order = lockOrder(probe.orderNo());
        long ledgerBalance = paymentService.lockCardBalance(probe.paymentId());
        CustomerCancel row = customerCancels.findByIdForUpdate(probe.cancelId()).orElseThrow();
        requireConfirmable(row, false);
        if (ledgerBalance != pgBalance && !Long.valueOf(pgBalance).equals(confirmedPgBalance)) {
            throw new OrderException("CANCEL_BALANCE_CONFIRM_REQUIRED",
                    "PG의 남은 금액(%d)이 장부 잔액(%d)과 다릅니다. 확인한 뒤 confirmedPgBalance 에 %d 를 넣어 다시 보내세요."
                            .formatted(pgBalance, ledgerBalance, pgBalance));
        }
        releaseClaimOf(order, row);
        row.notCanceled();
        row.resolvedBy(admin, reason);
        customerCancels.saveAndFlush(row);
    }

    /** 임대와 유예가 모두 지난 행만 사람이 확정하거나 마감한다. */
    void requireConfirmable(CustomerCancel row, boolean allowNotCanceled) {
        boolean open = row.getStatus().unresolved()
                || (allowNotCanceled && row.getStatus() == CustomerCancelStatus.NOT_CANCELED);
        if (!open) {
            throw new OrderException("CUSTOMER_CANCEL_ALREADY_FINISHED", "이미 끝난 취소입니다: " + row.getStatus());
        }
        if (!AppClock.now().isAfter(graceEnd(row))) {
            throw new OrderException("INVALID_STATE_TRANSITION", "임대와 유예가 모두 지난 뒤에 확정할 수 있습니다.");
        }
    }

    private Instant graceEnd(CustomerCancel row) {
        return row.getLeaseUntil().plus(missingGrace.compareTo(MIN_MISSING_GRACE) < 0 ? MIN_MISSING_GRACE : missingGrace);
    }

    private boolean applyToLedger(CustomerCancel row, String transactionKey, Instant canceledAt) {
        long cancelId = row.getId();
        return paymentService.applyLookedUpCancel(row.getPaymentId(), row.getCancelSeq(), Money.krw(row.getPlanCard()),
                row.getCancelReason(), transactionKey, canceledAt, new CustomerCancelHook() {
                    @Override
                    public SendSlip beforeSend(Long paymentId, int cancelSeq) {
                        throw new IllegalStateException("조회로 확정하는 취소는 PG 에 보내지 않습니다");
                    }

                    @Override
                    public void applied(String key) {
                        recordApplied(cancelId, key);
                    }
                });
    }

    /** 줄 취소의 진행 표식은 행에 적힌 시각과 같을 때만 푼다. */
    void releaseClaimOf(Order order, CustomerCancel row) {
        if (row.getClaimedAt() != null && row.getClaimedAt().equals(order.getLineCancelStartedAt())) {
            order.releaseLineCancel();
            orderRepository.saveAndFlush(order);
        }
    }

    /**
     * Phase 3 — 정산(짧은 tx). 카드 취소가 끝난 뒤 내부 자원을 되돌린다. 포인트·월렛 환불은 멱등이 아니다.
     * 이 요청의 행이 {@code SETTLING} 일 때만 처리하고, 이미 끝났으면 저장된 결과로 답한다. 롤백된 정산은 다시 불러도 된다.
     *
     * <p>첫 읽기로 주문을 잠근다(ADR-097). 카드 환불이 끝난 뒤라 버전 충돌로 지면 되살릴 길이 없다. 기다린 뒤에는
     * 앞 정산이 커밋한 값을 읽으므로, 겹친 취소의 이중 환불은 아래 잔액 확인이 막는다. 잠금은 주문 행, 취소 행 순서다.
     */
    @Transactional
    public CancelResult settle(String orderNo, Plan plan) {
        Order order = lockOrder(orderNo);
        // 카드 몫이 없으면 PG 단계가 없어 확인을 여기서 한다. 순번을 행보다 먼저 읽는다
        boolean cardless = plan.alloc().fromCard() == 0;
        int cancelSeq = cardless ? paymentService.nextCustomerCancelSeq(orderNo) : 0;
        Optional<Long> recorded = customerCancels.findIdByRequest(orderNo, plan.request().requestKey());
        if (recorded.isPresent()) {
            return settleRow(order, recorded.get());
        }
        if (cardless) {
            checkBeforeSend(orderNo, plan, cancelSeq);
        }
        CancelResult result = apply(order, plan);
        // 카드 몫이 없는 취소도 행을 남긴다. 남기지 않으면 응답을 저장하기 전에 죽었을 때 같은 키가 한 번 더 환불한다
        CustomerCancel row = CustomerCancel.settling(orderNo, plan);
        row.settled(result);
        customerCancels.saveAndFlush(row);
        return result;
    }

    /** 남아 있는 행의 정산을 이어서 마친다. 배치와 다시 온 요청이 쓴다. */
    @Transactional
    public CancelResult resume(String orderNo, long cancelId) {
        return settleRow(lockOrder(orderNo), cancelId);
    }

    private Order lockOrder(String orderNo) {
        return orderRepository.findByOrderNoForUpdate(orderNo)
                .orElseThrow(() -> OrderException.orderNotFound(orderNo));
    }

    private CancelResult settleRow(Order order, long cancelId) {
        CustomerCancel row = customerCancels.findByIdForUpdate(cancelId)
                .orElseThrow(() -> new IllegalStateException("취소 행이 없습니다: " + cancelId));
        if (row.getStatus() == CustomerCancelStatus.SETTLED) {
            return row.result();
        }
        if (row.getStatus() == CustomerCancelStatus.CLOSED_BY_OPERATOR) {
            throw closedByOperator();
        }
        // 카드 환불이 확정되지 않은 행으로 포인트, 월렛, 재고를 돌려주지 않는다
        if (row.getStatus() != CustomerCancelStatus.SETTLING) {
            throw new OrderException("CANCEL_OUTCOME_UNKNOWN", "카드 환불이 확정되지 않은 취소입니다: " + row.getStatus());
        }
        // 정산은 줄 취소 계산의 환불액만 계획과 견준다
        LineCancelCalculator.Outcome line = row.getOrderItemId() == null ? null
                : new LineCancelCalculator.Outcome(row.getLineRefund(), false, 0, false);
        Plan plan = new Plan(order.getUserId(),
                new RefundAllocation(row.getPlanPoint(), row.getPlanWallet(), row.getPlanCard()), row.isPlanFully(),
                row.getOrderItemId(), line, row.getBelowMinimumPolicy() == null ? null
                        : LineCancelCalculator.BelowMinimumPolicy.valueOf(row.getBelowMinimumPolicy()),
                0, 0, null, null);
        CancelResult result = apply(order, plan);
        row.settled(result);
        customerCancels.saveAndFlush(row);
        return result;
    }

    static OrderException closedByOperator() {
        return new OrderException("CANCEL_CLOSED_BY_OPERATOR",
                "이 취소는 담당자가 마감했습니다. 고객센터에 문의해 주세요.");
    }

    /** 실패 횟수와 다음 시각. 정산이 롤백된 뒤 따로 적고, 아직 {@code SETTLING} 일 때만 적는다. */
    @Transactional
    public void noteFailure(long cancelId, String errorKind) {
        customerCancels.findByIdForUpdate(cancelId)
                .filter(row -> row.getStatus() == CustomerCancelStatus.SETTLING)
                .ifPresent(row -> {
                    row.failed(errorKind);
                    customerCancels.saveAndFlush(row);
                });
    }

    @Transactional(readOnly = true)
    public List<Due> due(int limit) {
        return customerCancels.findByStatusAndNextRetryAtLessThanEqualOrderByNextRetryAtAsc(
                        CustomerCancelStatus.SETTLING, AppClock.now(), PageRequest.of(0, limit)).stream()
                .map(c -> new Due(c.getId(), c.getOrderNo()))
                .toList();
    }

    /** 거절한 줄 취소의 진행 표식을 푼다. 임대가 지나 다른 요청이 새로 세운 표식은 두고 간다. */
    @Transactional
    public void releaseClaim(String orderNo, Instant claimedAt) {
        Order order = lockOrder(orderNo);
        if (claimedAt.equals(order.getLineCancelStartedAt())) {
            order.releaseLineCancel();
            orderRepository.saveAndFlush(order);
        }
    }

    private CancelResult apply(Order order, Plan plan) {
        String orderNo = order.getOrderNo();
        RefundAllocation alloc = plan.alloc();

        // 정산마다 Order 버전을 올린다. 잠그지 않고 주문을 고치는 다른 경로가 옛 상태로 덮어쓰지 못한다.
        order.markCancelAttempted();
        orderRepository.saveAndFlush(order);

        // 계획한 뒤 다른 취소의 정산이 먼저 끝났을 수 있다. 그 취소가 같은 포인트나 월렛을
        // 돌려줬으면 옛 계획대로 또 돌려주지 않는다. 환불 메서드에는 상한이 없다(#597).
        long pointLeft = pointService.refundableAmount(orderNo);
        long walletLeft = walletService.refundableAmount(orderNo);
        boolean shortage = pointLeft < alloc.fromPoint() || walletLeft < alloc.fromWallet();
        if (shortage) {
            if (alloc.fromCard() == 0) {
                throw new OrderException("CANCEL_STATE_MISMATCH",
                        "같은 주문의 다른 취소가 먼저 끝났습니다. 주문을 다시 조회해 주세요.");
            }
            // 카드는 이미 환불됐다. 남은 만큼만 돌려주고 마친다. 줄 취소는 아래에서 잔액이 남은 상품 금액과 맞는지 본다
            alloc = new RefundAllocation(Math.min(pointLeft, alloc.fromPoint()),
                    Math.min(walletLeft, alloc.fromWallet()), alloc.fromCard());
        }

        // 줄 취소를 환불보다 먼저 반영한다. 이미 취소된 줄이면 여기서 멈춰 환불(비멱등)이 두 번 나가지 않는다.
        OrderItem canceledLine = null;
        boolean fully = plan.fully();
        if (plan.orderItemId() != null) {
            // 계획(Phase 1)과 지금 사이에 같은 주문의 다른 줄 취소가 끝났을 수 있다. 계획 때의 결과를 그대로 쓰면
            // 마지막 줄 판정과 할인 회수가 옛 상태 기준이 된다. 지금 상태로 다시 계산해 그 결과를 반영한다.
            LineCancelCalculator.Outcome fresh = order.previewLineCancel(plan.orderItemId(), plan.policy());
            if (fresh.refund() != plan.line().refund()) {
                // 카드 취소는 계획 금액으로 이미 나갔다. 다른 금액으로 내부 상태를 확정하지 않고 멈춘다(ADR-089 남은 위험).
                throw new OrderException("CANCEL_STATE_MISMATCH",
                        "같은 주문의 다른 취소와 겹쳐 환불액이 바뀌었습니다(계획 %d, 지금 %d)."
                                .formatted(plan.line().refund(), fresh.refund()));
            }
            canceledLine = order.applyLineCancel(plan.orderItemId(), fresh);
            fully = fresh.lastLine();
            order.releaseLineCancel();
            // 모자란 줄 취소는 마친 뒤의 잔액이 남은 상품 금액과 같을 때만 마친다. 다르면 모두 되돌리고 SETTLING 으로 둔다.
            // 다르게 마치면 잔액이 남은 채 주문이 닫혀 고객이 돌려받을 길이 없다(ADR-098)
            if (shortage && paymentService.cardBalance(orderNo) + pointLeft - alloc.fromPoint()
                    + walletLeft - alloc.fromWallet() != order.remainingPaid()) {
                throw new OrderException("CANCEL_STATE_MISMATCH",
                        "같은 주문의 다른 취소와 겹쳐 취소를 마무리하지 못했습니다. 고객센터에 문의해 주세요.");
            }
        }

        if (alloc.fromPoint() > 0) {
            pointService.refund(plan.userId(), alloc.fromPoint(), orderNo);
        }
        if (alloc.fromWallet() > 0) {
            walletService.refund(plan.userId(), alloc.fromWallet(), orderNo);
        }

        // 적립 회수 — 실결제액(카드+월렛)으로 낸 몫을 되돌렸으니 그 몫의 적립도 회수한다(포인트 파밍 방지).
        // 포인트로 낸 몫은 적립 대상이 아니었으니 회수 대상도 아니다.
        long refundedMoney = alloc.fromWallet() + alloc.fromCard();
        pointService.reverseEarn(plan.userId(), refundedMoney * CheckoutTx.EARN_RATE_PERCENT / 100, orderNo);

        // 다른 취소가 주문을 닫으면서 이 줄의 재고까지 되돌렸으면 또 올리지 않는다
        if (canceledLine != null && !closure.alreadyRestocked(order)) {
            // 줄 단위라 그 줄의 수량만큼 재고를 되돌릴 수 있다(금액 단위 부분취소는 못 하던 일).
            stockDeductionService.restore(canceledLine.getProductId(), canceledLine.getQuantity());
        }

        boolean forceCanceled = paymentService.hasForceCancel(orderNo);
        if (!fully && !forceCanceled && order.remainingPaid() > 0) {
            // 겹친 취소(금액 취소끼리, 줄 취소와 금액 취소)가 합쳐 남은 돈을 모두 돌려줬을 수 있다. 계획이 아니라 지금 잔액으로 본다.
            // 남은 줄이 0원뿐이면 잔액 0 이 정상이다. 고객이 취소하지 않은 그 줄은 닫지 않는다
            fully = closure.nothingLeft(orderNo);
        }
        boolean closes = fully && order.getStatus() == OrderStatus.PAID;
        if (closes) {
            // 전액 취소: 차감했던 재고를 복원하고 주문을 CANCELED로 전이한다. 앞서 줄 단위로 취소해 이미
            // 되돌린 줄은 건너뛴다.
            for (OrderItem item : order.getItems()) {
                if (!item.isCanceled()) {
                    stockDeductionService.restore(item.getProductId(), item.getQuantity());
                }
            }
            order.cancel();
        }
        // 금액 단위 부분취소는 수량 단위 재고에 매핑되지 않아 복원하지 않는다. 주문은 PAID 유지.

        // 강제 취소가 낀 주문은 지금 잔액으로 한 번 더 판정한다(ADR-097). 고객 취소만 있으면 위 판정 그대로다
        boolean closedByBalance = false;
        if (forceCanceled) {
            if (closes) {
                closure.reverseRemainingEarn(order);
            } else {
                closedByBalance = closure.closeWithoutRestock(order);
            }
        }

        if (closes || closedByBalance || canceledLine != null) {
            // 상태 전이와 줄 취소를 saveAndFlush 한 번으로 명시 영속한다. 이 경로는 조회와 변경 사이에 트랜잭션
            // 경계가 있어 엔티티가 detached일 수 있고, 그러면 dirty check가 아예 동작하지 않는다
            // (ReadOnlyFlushSemanticsTest ④). 같은 엔티티를 두 번 저장하면 마지막 줄 취소에서 낙관 충돌이 났다(#509).
            orderRepository.saveAndFlush(order);
        }

        if (canceledLine != null && order.hasCoupon()) {
            // 플랫폼 부담분은 결제 쪽에 흔적이 없어 주문이 직접 알린다. 줄 상태와 같은 트랜잭션에서 발행해
            // 이벤트 레지스트리(Outbox)가 함께 커밋한다.
            events.publishEvent(new OrderCouponSubsidyChangedEvent(
                    orderNo, order.getSellerId(), order.getCouponSeq(), order.platformSubsidy()));
        }

        return new CancelResult(orderNo, order.getStatus(),
                alloc.fromPoint(), alloc.fromWallet(), alloc.fromCard(), fully);
    }
}
