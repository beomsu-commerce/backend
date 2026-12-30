package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.payment.PaymentException;
import com.beomsu.becommerce.payment.PaymentService;
import com.beomsu.becommerce.payment.PgCancelHistory;
import com.beomsu.becommerce.shared.AppClock;
import com.beomsu.becommerce.shared.DomainException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 결과를 모르는 고객 취소를 <b>PG 조회로만</b> 확정한다(ADR-099). 취소를 다시 보내지 않는다. 조회는 트랜잭션 밖에서 하고
 * 결과를 쓰는 일은 {@link CancelTx} 가 잠그고 다시 확인한 뒤에 한다.
 *
 * <p>조회 결과가 이 취소의 것이라는 근거는 둘뿐이다. 사유 끝의 표식과, 이 취소의 성공 응답에서 받아 둔 거래키다.
 */
class CancelLookup {

    private static final Logger log = LoggerFactory.getLogger(CancelLookup.class);

    private static final Pattern CUSTOMER_MARKER = Pattern.compile("\\[CC-[0-9a-f]{32}]$");
    private static final String DONE = "DONE";

    enum Checked {
        /** 조회할 때가 아니거나 이미 끝났다 */
        SKIPPED,
        REFUNDED,
        NOT_CANCELED,
        /** 조회는 됐으나 아직 정할 수 없다 */
        WAITING,
        /** PG 조회가 실패했다 */
        LOOKUP_FAILED,
        /** 조회 서킷이 열려 PG 에 보내지 않았다 */
        CIRCUIT_OPEN
    }

    record Result(Checked checked, String orderNo) {
    }

    private final CancelTx cancelTx;
    private final PaymentService paymentService;

    CancelLookup(CancelTx cancelTx, PaymentService paymentService) {
        this.cancelTx = cancelTx;
        this.paymentService = paymentService;
    }

    Result check(long cancelId, boolean byRequest) {
        CancelTx.Probe probe = cancelTx.prepareLookup(cancelId, byRequest).orElse(null);
        if (probe == null) {
            return new Result(Checked.SKIPPED, null);
        }
        return new Result(decide(probe), probe.orderNo());
    }

    private Checked decide(CancelTx.Probe probe) {
        Instant queriedAt = AppClock.now();
        Optional<PgCancelHistory> history;
        try {
            history = paymentService.lookupCancels(probe.paymentId());
        } catch (RuntimeException e) {
            log.warn("고객 취소 조회 실패 cancelId={} kind={}", probe.cancelId(), e.getClass().getSimpleName());
            cancelTx.noteLookup(probe.cancelId(), "LOOKUP_FAILED " + e.getClass().getSimpleName());
            return e instanceof CallNotPermittedException ? Checked.CIRCUIT_OPEN : Checked.LOOKUP_FAILED;
        }
        if (history.isEmpty()) {
            return waiting(probe, "LOOKUP_UNAVAILABLE");
        }
        List<PgCancelHistory.Cancel> mine = mine(probe, history.get());
        if (mine.isEmpty()) {
            return cancelTx.closeNotCanceled(probe, history.get().pgBalance(), queriedAt)
                    ? Checked.NOT_CANCELED : waiting(probe, "PG_CANCEL_NOT_FOUND");
        }
        PgCancelHistory.Cancel found = mine.get(0);
        if (mine.size() != 1 || !DONE.equals(found.status()) || found.amount() != probe.cardAmount()
                || found.usedByLedger()) {
            log.error("PG 의 취소 내역이 맞지 않아 사람이 확인해야 함 cancelId={} orderNo={} count={}",
                    probe.cancelId(), probe.orderNo(), mine.size());
            return waiting(probe, "PG_CANCEL_MISMATCH");
        }
        return cancelTx.confirmLookedUp(probe, found.transactionKey(), canceledAt(found, queriedAt))
                ? Checked.REFUNDED : waiting(probe, "LEDGER_CANNOT_APPLY");
    }

    private Checked waiting(CancelTx.Probe probe, String why) {
        cancelTx.noteLookup(probe.cancelId(), why);
        return Checked.WAITING;
    }

    /** 사람의 「환불됨」. 금액과 시각은 사람이 넣지 않고 조회 결과에서 가져온다. */
    void confirmRefunded(long cancelId, String transactionKey, String admin, String reason) {
        CancelTx.Probe probe = cancelTx.confirmTarget(cancelId, true);
        Instant queriedAt = AppClock.now();
        PgCancelHistory.Cancel found = required(probe).cancels().stream()
                .filter(c -> transactionKey.equals(c.transactionKey()))
                .findFirst()
                .orElseThrow(() -> rejected("PG에 그 거래키의 취소가 없습니다."));
        if (!DONE.equals(found.status())) {
            throw rejected("PG의 취소가 끝난 상태가 아닙니다: " + found.status());
        }
        if (found.amount() != probe.cardAmount()) {
            throw rejected("PG 취소 금액(%d)이 이 취소의 카드 몫(%d)과 다릅니다.".formatted(found.amount(), probe.cardAmount()));
        }
        if (found.usedByLedger()) {
            throw rejected("장부가 이미 쓴 거래키입니다.");
        }
        if (found.forceCancel()) {
            throw rejected("강제 취소의 거래입니다.");
        }
        if (found.reason() != null && CUSTOMER_MARKER.matcher(found.reason()).find()
                && !found.reason().endsWith(probe.marker())) {
            throw rejected("다른 고객 취소의 거래입니다.");
        }
        cancelTx.resolveRefunded(probe, transactionKey, canceledAt(found, queriedAt), admin, reason);
    }

    /** 사람의 「환불되지 않음」. */
    void confirmNotRefunded(long cancelId, Long confirmedPgBalance, String admin, String reason) {
        CancelTx.Probe probe = cancelTx.confirmTarget(cancelId, false);
        PgCancelHistory history = required(probe);
        if (!mine(probe, history).isEmpty()) {
            throw rejected("PG에 이 취소의 내역이 있습니다.");
        }
        cancelTx.resolveNotRefunded(probe, history.pgBalance(), confirmedPgBalance, admin, reason);
    }

    private PgCancelHistory required(CancelTx.Probe probe) {
        try {
            return paymentService.lookupCancels(probe.paymentId()).orElseThrow(CancelLookup::unavailable);
        } catch (DomainException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("확정을 위한 조회 실패 cancelId={} kind={}", probe.cancelId(), e.getClass().getSimpleName());
            throw unavailable();
        }
    }

    private static List<PgCancelHistory.Cancel> mine(CancelTx.Probe probe, PgCancelHistory history) {
        return history.cancels().stream()
                .filter(c -> (c.reason() != null && c.reason().endsWith(probe.marker()))
                        || (probe.pgTransactionKey() != null && probe.pgTransactionKey().equals(c.transactionKey())))
                .toList();
    }

    private static Instant canceledAt(PgCancelHistory.Cancel cancel, Instant queriedAt) {
        return cancel.canceledAt() != null ? cancel.canceledAt() : queriedAt;
    }

    private static OrderException rejected(String why) {
        return new OrderException("CANCEL_RESOLUTION_REJECTED", why);
    }

    private static PaymentException unavailable() {
        return new PaymentException("CANCEL_LOOKUP_UNAVAILABLE",
                "PG 조회를 할 수 없습니다. 잠시 뒤 다시 하거나, 장부를 움직이지 않고 마감하세요.");
    }
}
