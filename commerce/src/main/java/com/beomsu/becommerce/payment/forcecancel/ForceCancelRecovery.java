package com.beomsu.becommerce.payment.forcecancel;

import com.beomsu.becommerce.payment.pg.PgCancelEntry;
import com.beomsu.becommerce.payment.pg.PgCancelInquiry;
import com.beomsu.becommerce.payment.pg.PgClient;
import com.beomsu.becommerce.shared.AppClock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;

/**
 * 결과를 모르는 강제 취소를 <b>조회로만</b> 확정한다(ADR-095 6번). 취소를 다시 보내지 않는다.
 * 조회는 트랜잭션 밖에서 한다.
 */
@Service
public class ForceCancelRecovery {

    private static final Logger log = LoggerFactory.getLogger(ForceCancelRecovery.class);
    private static final int CHUNK = 100;

    private final ForceCancelRequestRepository repository;
    private final ForceCancelTx tx;
    private final PgClient pgClient;

    ForceCancelRecovery(ForceCancelRequestRepository repository, ForceCancelTx tx, PgClient pgClient) {
        this.repository = repository;
        this.tx = tx;
        this.pgClient = pgClient;
    }

    /** @return 이번에 EXECUTED 나 FAILED 로 닫은 건수 */
    public int recover() {
        List<Long> due = repository.findIdsDueForCheck(AppClock.now(), PageRequest.of(0, CHUNK));
        int closed = 0;
        for (long requestId : due) {
            try {
                if (check(requestId)) {
                    closed++;
                }
            } catch (RuntimeException e) {
                log.warn("강제취소 복구 실패 requestId={} cause={}", requestId, e.getClass().getSimpleName());
            }
        }
        return closed;
    }

    private boolean check(long requestId) {
        ForceCancelTx.Probe probe = tx.prepareCheck(requestId).orElse(null);
        if (probe == null) {
            return false;
        }
        Instant queriedAt = AppClock.now();
        PgCancelInquiry inquiry = pgClient.lookupCancellation(probe.paymentKey(), probe.provider());
        if (inquiry.kind() != PgCancelInquiry.Kind.FOUND) {
            return false;   // 알 수 없음 — 유예가 지나도 실패로 닫지 않는다
        }
        List<PgCancelEntry> mine = inquiry.cancels().stream()
                .filter(c -> c.reason() != null && c.reason().endsWith(probe.marker()))
                .toList();
        if (mine.isEmpty()) {
            return tx.closeMissing(requestId, inquiry.balanceAmount(), queriedAt);
        }
        PgCancelEntry done = mine.stream().filter(c -> "DONE".equals(c.status())).findFirst().orElse(null);
        if (done == null) {
            return false;
        }
        if (done.amount() != probe.amount()) {
            log.error("PG 취소 금액이 요청과 다름 requestId={} requested={} pg={}", requestId, probe.amount(), done.amount());
            return false;
        }
        return tx.applySuccess(requestId, done.transactionKey(),
                done.canceledAt() != null ? done.canceledAt() : queriedAt).applied() == ForceCancelTx.Applied.APPLIED;
    }
}
