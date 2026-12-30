package com.beomsu.becommerce.payment.internal;

import com.beomsu.becommerce.shared.AppClock;

import com.beomsu.becommerce.payment.CustomerCancelHook;
import com.beomsu.becommerce.payment.PaymentStatus;
import com.beomsu.becommerce.payment.PaymentService;
import com.beomsu.becommerce.payment.PaymentException;
import com.beomsu.becommerce.payment.PaymentCanceledEvent;
import com.beomsu.becommerce.order.internal.CheckoutTx;
import com.beomsu.becommerce.payment.pg.PgCancelResult;
import com.beomsu.becommerce.shared.Money;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * 취소 사가의 <b>트랜잭션 경계</b> — 대상 확정(Phase 1)과 결과 반영(Phase 3)을 각각 짧은 트랜잭션으로
 * 담는다. 그 사이의 PG 취소 호출(Phase 2)은 {@link PaymentService}가 트랜잭션 밖에서 한다.
 *
 * <p><b>왜 나눴나</b> — 외부 API를 트랜잭션 안에서 부르면 두 가지가 깨진다. 첫째, 느린 PG가 응답할
 * 때까지 DB 커넥션을 붙잡아 폭주 시 풀이 마른다. 둘째, PG 취소가 성공한 뒤 커밋이 실패하면 롤백이
 * 오히려 불일치를 만든다(PG는 취소됐는데 우리 장부는 안 취소됨). 승인 경로가 {@code CheckoutTx}로
 * 같은 문제를 이미 푼 방식을 취소에도 그대로 적용한다.
 *
 * <p><b>왜 PG를 먼저 부르고 나중에 기록하나</b> — 반대 순서(기록 먼저)면 PG 취소가 실패했을 때
 * 우리만 취소로 남는다. Phase 3이 실패하면 고객 취소는 보내기 전에 남긴 행을 PG 조회로 확정하고
 * 다시 보내지 않는다(ADR-099). 보상 태스크는 같은 순번으로 다시 보내고, PG가 첫 응답을 재생하면 그것으로 반영한다.
 * 재시도를 다 쓰면 운영자에게 넘긴다. PG는 금액을 비교하지 않으므로 반영 전에 응답의 금액을 요청과 대조한다(ADR-096).
 *
 * <p>별도 빈으로 둔 이유: 비트랜잭션 오케스트레이터가 이 메서드들을 프록시로 호출해야
 * {@code @Transactional}이 실제 경계가 된다(자기호출이면 우회된다).
 */
@Component
@RequiredArgsConstructor
// 같은 모듈의 API(루트)가 참조하므로 public 이다. Modulith 문서가 짚듯 internal 에 있어도
// public 이면 컴파일러는 막지 못하며, 모듈 밖 접근은 ModularityTests 의 allowedDependencies 가 막는다.
public class PaymentCancelTx {

    private static final Logger log = LoggerFactory.getLogger(PaymentCancelTx.class);

    /** 이력 사유에서 PG 거래키 앞에 붙는 글자. 수동 확정이 이미 쓴 키를 거를 때 쓴다. */
    public static final String PG_KEY_MARK = " · PG거래키=";

    public static final List<PaymentStatus> CANCELABLE =
            List.of(PaymentStatus.DONE, PaymentStatus.PARTIAL_CANCELED);

    /**
     * 아직 결과가 확정되지 않은 상태 — 승인 응답을 못 받았거나(UNKNOWN) 진행 중(IN_PROGRESS)이다.
     * 이 결제들은 "취소 대상 없음"이 아니라 "아직 취소를 판단할 수 없음"이다.
     */
    private static final List<PaymentStatus> UNRESOLVED =
            List.of(PaymentStatus.UNKNOWN, PaymentStatus.IN_PROGRESS);

    private final PaymentRepository paymentRepository;
    private final ApplicationEventPublisher events;

    /**
     * 취소 대상 — Phase 2가 PG를 부르고 Phase 3이 다시 찾는 데 쓰는 키.
     *
     * <p>결제 식별자가 아니라 {@code paymentKey}로 잡는다. PG 취소가 이 키로 이뤄지므로, 재시도가
     * 같은 키로 같은 결제를 다시 집는다.
     *
     * <p>{@code cancelSeq}는 몇 번째 <b>고객</b> 취소인가다(강제 취소는 세지 않는다). 실패한 취소는 순번을 소비하지
     * 않으므로 재시도는 같은 순번을 다시 계산한다(멱등). 앞 취소가 반영되기 전에 온 다른 취소도 같은 순번이라,
     * 반영 단계가 금액과 순번으로 거른다(ADR-096).
     */
    /**
     * 취소 대상.
     *
     * <p>{@code provider}는 이 결제를 승인한 PG다. 취소를 그리로 보내야 한다. {@code slip} 은 고객 취소의 확인이 돌려준
     * 값이고, 남길 것이 없는 취소는 null 이다.
     */
    public record CancelTarget(String paymentKey, int cancelSeq, String provider, CustomerCancelHook.SendSlip slip) {

        public CancelTarget(String paymentKey, int cancelSeq, String provider) {
            this(paymentKey, cancelSeq, provider, null);
        }
    }

    /** PG 취소 조회에 쓸 값과, 장부가 이미 쓴 거래키를 거르는 데 쓰는 이력 사유. */
    public record InquiryTarget(String paymentKey, String provider, List<String> historyReasons) {

        public boolean used(String transactionKey) {
            return transactionKey != null
                    && historyReasons.stream().anyMatch(r -> r != null && r.endsWith(PG_KEY_MARK + transactionKey));
        }
    }

    /** {@link #apply} 의 결과. 거절을 예외로 던지면 보상 실행기의 바깥 트랜잭션이 롤백된다(#572). */
    public enum ApplyResult {
        APPLIED,
        /** 이 순번은 다른 호출이 이미 반영했다. 이번 요청의 성공이 아니다(ADR-096) */
        ALREADY_APPLIED,
        /** PG 응답에서 취소 금액을 확정할 수 없다 */
        AMOUNT_UNKNOWN,
        /** PG 응답의 금액이 요청과 다르다. 앞 취소의 응답이 재생된 것이다 */
        AMOUNT_DIFFERS,
        /** 강제 취소가 진행 중이라 "이미 취소됨"을 반영하지 않았다 */
        IN_PROGRESS,
        /** 장부가 이미 전액 취소라 "이미 취소됨"으로 더 반영할 것이 없다 */
        ALREADY_SETTLED,
        /** PG 결과를 장부에 맞출 수 없다 */
        STATE_MISMATCH
    }

    /**
     * Phase 1 — 취소 대상 확정(짧은 tx, 읽기 전용). 취소 가능 여부까지 여기서 걸러
     * <b>불가능한 취소를 PG에 보내지 않는다</b>. 상태는 바꾸지 않는다.
     *
     * <p>{@link PaymentException} 은 롤백 표시를 남기지 않는다. 보상 실행기의 트랜잭션에 참여해 불리는데,
     * 여기서 나간 예외는 "이미 취소됨"·"미확정" 같은 답이고 실행기가 받아서 태스크 상태를 적어야 한다.
     * 표시를 남기면 그 기록이 커밋에서 사라진다(#572). 이 메서드는 읽기만 하므로 커밋될 쓰기가 없다.
     * 예외를 받지 않고 위로 던지는 호출자의 트랜잭션은 그대로 롤백된다.
     */
    @Transactional(readOnly = true, noRollbackFor = PaymentException.class)
    public CancelTarget resolveByOrderNo(String orderNo, Money cancelAmount) {
        return resolveByOrderNo(orderNo, cancelAmount, CustomerCancelHook.NONE);
    }

    /**
     * 순번을 정한 <b>뒤에</b> 고객 취소의 확인을 부른다. 순서가 바뀌면 안 된다(ADR-098). 확인이 「보내는 중」인 행을 남기므로
     * 읽기 전용이 아니다(ADR-099). 결제는 잠그지 않는다.
     */
    @Transactional(noRollbackFor = PaymentException.class)
    public CancelTarget resolveByOrderNo(String orderNo, Money cancelAmount, CustomerCancelHook hook) {
        Payment payment = paymentRepository.findFirstByOrderNoAndStatusIn(orderNo, CANCELABLE)
                .orElseThrow(() -> notCancelable(orderNo));
        CancelTarget target = target(payment, cancelAmount);
        CustomerCancelHook.SendSlip slip = hook.beforeSend(payment.getId(), target.cancelSeq());
        return new CancelTarget(target.paymentKey(), target.cancelSeq(), target.provider(), slip);
    }

    /**
     * 취소 가능한 결제가 없을 때 <b>실제 존재하는 상태를 조회해</b> 사유를 나눈다:
     * <ul>
     *   <li>행 없음 → {@code PAYMENT_NOT_FOUND}(보상 실행기가 FAILED로 올린다)</li>
     *   <li>미확정(UNKNOWN·IN_PROGRESS) 또는 설명되지 않는 상태 조합 → {@code PAYMENT_UNRESOLVED}(보류, PENDING 유지)</li>
     *   <li>이미 취소 확정(CANCELED) → {@code PAYMENT_ALREADY_SETTLED}(보상 완료로 DONE)</li>
     *   <li>ABORTED 있음 → {@code PAYMENT_APPROVAL_FAILED}(DONE, 사유에 "승인 실패")</li>
     *   <li>EXPIRED·READY 뿐 → {@code PAYMENT_APPROVAL_FAILED}(DONE, 사유에 실제 상태 — "승인 실패" 아님)</li>
     * </ul>
     *
     * <p>보상 실행기가 이 사유들을 같은 코드로 받으면 "없다 = 이미 보상됐다"로 읽는다.
     * 그런데 없는 이유는 여럿이다 — 잘못된 주문번호, 아직 확정 전, 승인된 적 없음, 유효시간 경과.
     * <b>확정할 수 없는 것을 완료로 확정하면 보상이 조용히 사라진다.</b> 완료로 닫는 경우에도
     * 원인을 사실대로 적어, "승인 실패"와 "승인된 원거래 없음"이 운영에서 구분되게 한다.
     */
    private PaymentException notCancelable(String orderNo) {
        boolean everExisted = paymentRepository.existsByOrderNo(orderNo);
        if (!everExisted) {
            return new PaymentException("PAYMENT_NOT_FOUND",
                    "취소할 결제를 찾을 수 없습니다: " + orderNo);
        }
        // 결제는 있는데 취소 가능(DONE·PARTIAL_CANCELED) 상태가 아니다. "없다 = 이미 보상됐다"로
        // 뭉뚱그리면 안 된다 — 사유가 여럿이고, 그중 미확정은 "아직"일 뿐이다.
        if (paymentRepository.findFirstByOrderNoAndStatusIn(orderNo, UNRESOLVED).isPresent()) {
            // UNKNOWN·IN_PROGRESS — 취소할지 말지를 아직 판단할 수 없다. 복구 배치가 조회로 확정한
            // 뒤 다음 주기에 정상 경로를 탄다. 완료로 닫으면 보상이 조용히 사라진다.
            return new PaymentException("PAYMENT_UNRESOLVED",
                    "결제 결과가 확정되지 않아 취소할 수 없습니다(미확정 결제 존재): " + orderNo
                            + ". 복구 배치가 조회로 확정한 뒤 취소하십시오.");
        }
        if (paymentRepository.findFirstByOrderNoAndStatusIn(orderNo,
                List.of(PaymentStatus.CANCELED)).isPresent()) {
            // 이미 (전액) 취소 확정됐다 = 보상이 이미 이뤄졌다.
            return new PaymentException("PAYMENT_ALREADY_SETTLED",
                    "이미 취소됐거나 취소할 수 없는 상태입니다: " + orderNo);
        }
        // 취소 확정(DONE·PARTIAL_CANCELED)도 미확정도 아니다. 남을 수 있는 건 READY·ABORTED·EXPIRED 뿐이다
        // (그 밖의 상태는 위에서 걸러졌다). <b>실제 존재하는 상태를 조회</b>해 사유를 사실대로 만든다 —
        // READY·EXPIRED 를 "승인 실패"로 뭉뚱그리면 운영이 원인을 잘못 읽는다.
        boolean aborted = present(orderNo, PaymentStatus.ABORTED);
        boolean expired = present(orderNo, PaymentStatus.EXPIRED);
        boolean ready = present(orderNo, PaymentStatus.READY);
        if (!aborted && !expired && !ready) {
            // 결제 행은 있는데 우리가 아는 어느 사유로도 설명되지 않는 상태 조합이다 — 조용히 닫지 않고 보류한다.
            return new PaymentException("PAYMENT_UNRESOLVED",
                    "취소 대상 상태를 확정할 수 없습니다(알 수 없는 상태 조합): " + orderNo
                            + ". 복구 배치가 조회로 확정한 뒤 취소하십시오.");
        }
        if (aborted) {
            // 승인 실패가 하나라도 있으면 "승인 실패" 문구를 유지한다(운영 알림 계약).
            return new PaymentException("PAYMENT_APPROVAL_FAILED",
                    "승인 실패 확정 — 취소할 원거래 없음: " + orderNo);
        }
        // EXPIRED·READY 뿐 — 승인이 난 원거래 자체가 없다. 실제 상태를 담아 사실대로 적는다.
        return new PaymentException("PAYMENT_APPROVAL_FAILED",
                "승인된 원거래 없음(상태: " + statusList(ready, expired) + "): " + orderNo);
    }

    /** 주문에 해당 상태의 결제 행이 하나라도 있는지. */
    private boolean present(String orderNo, PaymentStatus status) {
        return paymentRepository.findFirstByOrderNoAndStatusIn(orderNo, List.of(status)).isPresent();
    }

    /** READY·EXPIRED 중 실제로 존재하는 것만 나열한다(둘 다면 둘 다). */
    private static String statusList(boolean ready, boolean expired) {
        if (ready && expired) {
            return "READY, EXPIRED";
        }
        return ready ? "READY" : "EXPIRED";
    }

    private static CancelTarget target(Payment payment, Money cancelAmount) {
        if (payment.getActiveForceCancelId() != null) {
            throw new PaymentException("CANCEL_IN_PROGRESS",
                    "이 결제의 강제취소가 진행 중이라 취소할 수 없습니다. 끝난 뒤 다시 시도하세요.");
        }
        payment.validateCancelable(cancelAmount);
        return new CancelTarget(payment.getPaymentKey(), payment.nextCustomerCancelSeq(), payment.getPgProvider());
    }

    /**
     * Phase 3 — PG 취소 성공을 결제에 반영(짧은 tx)하고 취소 이벤트를 발행한다.
     *
     * <p><b>중복 반영은 상태가 아니라 취소 순번으로 막는다.</b> 상태로 보면 부분취소가 막히지 않는다 —
     * {@code PARTIAL_CANCELED}는 여전히 취소 가능한 상태라 재진입이 그대로 통과해 잔액이 한 번 더
     * 깎인다. 이 결제에 N번째 고객 취소가 이미 반영됐는지를 직접 물으면 전액·부분이 같은 규칙으로 닫힌다.
     * 순번은 요청마다 새로 계산하므로, 이미 반영돼 있다면 다른 호출이 같은 순번을 먼저 쓴 것이다.
     *
     * <p>결제를 잠그고 읽는다. 강제 취소와 겹칠 때 PG 성공 뒤 낙관적 락 충돌로 기록을 잃지 않게 한다.
     *
     * <p>{@code hook.applied()} 는 모든 거절 판정을 지나 반영이 정해진 뒤에만 부른다.
     */
    @Transactional
    public ApplyResult apply(String paymentKey, int cancelSeq, Money cancelAmount, String reason,
                             PgCancelResult result, CustomerCancelHook hook) {
        // canceledAt은 <지금>이 맞다 — 취소가 방금 일어났다. 소비 쪽 시계를 쓰면 아웃박스 지연만큼 거래일이 밀린다(ADR-013)
        return applyAt(paymentKey, cancelSeq, cancelAmount, reason, result, null, hook);
    }

    /**
     * 조회로 확정한 취소의 반영(ADR-099). 판정은 {@link #apply} 와 같고, 취소 시각은 PG 가 적은 것을 쓴다. 부른 쪽이 결제를
     * 먼저 잠근 트랜잭션에 참여한다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ApplyResult applyLookedUp(long paymentId, int cancelSeq, Money cancelAmount, String reason,
                                     String transactionKey, Instant canceledAt, CustomerCancelHook hook) {
        Payment payment = locked(paymentId);
        return applyAt(payment.getPaymentKey(), cancelSeq, cancelAmount, reason,
                new PgCancelResult(transactionKey, cancelAmount.minorUnit()), canceledAt, hook);
    }

    /** 결제를 잠그고 장부 잔액을 읽는다. 조회 결과를 쓰는 트랜잭션이 취소 행보다 먼저 부른다(ADR-099). */
    @Transactional(propagation = Propagation.MANDATORY)
    public long lockBalance(long paymentId) {
        return locked(paymentId).getBalanceAmount();
    }

    @Transactional(readOnly = true)
    public InquiryTarget inquiryTarget(long paymentId) {
        Payment payment = paymentRepository.findById(paymentId)
                .orElseThrow(() -> new PaymentException("PAYMENT_NOT_FOUND", "결제를 찾을 수 없습니다: " + paymentId));
        return new InquiryTarget(payment.getPaymentKey(), payment.getPgProvider(),
                payment.getHistories().stream().map(PaymentHistory::getReason).filter(Objects::nonNull).toList());
    }

    private Payment locked(long paymentId) {
        Payment payment = paymentRepository.findById(paymentId)
                .orElseThrow(() -> new PaymentException("PAYMENT_NOT_FOUND", "결제를 찾을 수 없습니다: " + paymentId));
        paymentRepository.lockForUpdate(payment);
        return payment;
    }

    private ApplyResult applyAt(String paymentKey, int cancelSeq, Money cancelAmount, String reason,
                                PgCancelResult result, Instant canceledAt, CustomerCancelHook hook) {
        Payment payment = paymentRepository.findByPaymentKey(paymentKey)
                .orElseThrow(() -> new PaymentException("PAYMENT_NOT_FOUND",
                        "취소를 반영할 결제를 찾을 수 없습니다."));
        paymentRepository.lockForUpdate(payment);
        if (payment.isCustomerCancelApplied(cancelSeq)) {
            return ApplyResult.ALREADY_APPLIED;
        }
        // "이미 취소됨"은 PG 잔액이 0이라는 뜻일 뿐 이번 금액을 취소했다는 뜻이 아니다. 장부 잔액 전부일 때만 반영한다
        if (result.alreadyCanceled()) {
            if (payment.getActiveForceCancelId() != null) {
                return ApplyResult.IN_PROGRESS;
            }
            // 잔액 0 과의 금액 비교보다 먼저 본다. 끝난 결제를 불일치로 올리면 거짓 경보가 된다
            if (payment.getStatus() == PaymentStatus.CANCELED) {
                return ApplyResult.ALREADY_SETTLED;
            }
            if (cancelAmount.minorUnit() != payment.getBalanceAmount()) {
                return ApplyResult.STATE_MISMATCH;
            }
        } else if (result.canceledAmount() == null) {
            log.warn("PG 취소 응답에 금액이 없어 반영하지 않음 paymentId={} amount={}", payment.getId(), cancelAmount.minorUnit());
            return ApplyResult.AMOUNT_UNKNOWN;
        } else if (result.canceledAmount() != cancelAmount.minorUnit()) {
            log.warn("PG 취소 금액이 요청과 달라 반영하지 않음 paymentId={} amount={} pgAmount={}",
                    payment.getId(), cancelAmount.minorUnit(), result.canceledAmount());
            return ApplyResult.AMOUNT_DIFFERS;
        }
        if (!CANCELABLE.contains(payment.getStatus()) || cancelAmount.minorUnit() > payment.getBalanceAmount()) {
            log.error("PG 취소는 성공했으나 장부에 반영할 수 없음 paymentId={} status={} balance={} amount={}",
                    payment.getId(), payment.getStatus(), payment.getBalanceAmount(), cancelAmount.minorUnit());
            return ApplyResult.STATE_MISMATCH;
        }
        payment.cancel(cancelAmount, TriggeredBy.USER, auditReason(reason, result.transactionKey()));
        publishCanceled(payment, cancelAmount, canceledAt != null ? canceledAt : AppClock.now());
        hook.applied(result.transactionKey());
        return ApplyResult.APPLIED;
    }

    /** 강제 취소 반영. 요청 · 결제를 잠근 호출자의 트랜잭션에서만 부른다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void applyForce(Payment payment, Money cancelAmount, String reason, String pgTransactionKey,
                           Instant canceledAt) {
        payment.cancelByForce(cancelAmount, auditReason(reason, pgTransactionKey));
        publishCanceled(payment, cancelAmount, canceledAt);
    }

    /**
     * PG 취소 거래키를 이력에 남긴다. 취소 대사는 이 키로만 PG 기록과 조인할 수 있는데, 버리면 "이 취소가 PG의
     * 어느 거래였나"를 되짚을 방법이 사라진다.
     */
    private static String auditReason(String reason, String pgTransactionKey) {
        return pgTransactionKey == null || pgTransactionKey.isBlank()
                ? reason
                : reason + PG_KEY_MARK + pgTransactionKey;
    }

    private void publishCanceled(Payment payment, Money cancelAmount, Instant canceledAt) {
        // 취소 전이를 이벤트 발행 전에 flush로 확정한다.
        paymentRepository.saveAndFlush(payment);
        // 순번은 결제 전체 순번이다(원장 · 정산 · 대사의 중복 방지). 잔액은 절대값이라 정산이 멱등하게 반영한다
        events.publishEvent(new PaymentCanceledEvent(
                payment.getOrderNo(), payment.getId(), payment.getCancelCount(), cancelAmount.minorUnit(),
                payment.getBalanceAmount(), payment.getStatus() == PaymentStatus.CANCELED, canceledAt));
    }
}
