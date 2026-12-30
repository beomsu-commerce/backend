package com.beomsu.becommerce.payment.pg;

import com.beomsu.becommerce.shared.AppClock;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.springframework.web.client.ResourceAccessException;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;

/**
 * 상태 있는 PG 대역(ADR-095, ADR-096 검증). 멱등키별 첫 응답 재생(금액도 처음 것), 남은 금액, 취소 이력, "이미 취소됨",
 * 처리 뒤 응답 유실, 보내기 전 실패를 흉내 낸다.
 */
public class LedgerPgStub implements PgClient {

    public enum Fault {
        /** 연결 거부 — PG 는 아무것도 하지 않는다 */
        BEFORE_SEND,
        /** PG 는 처리했고 응답만 잃는다 */
        LOSE_RESPONSE,
        /** PG 는 처리했는데 응답에 취소 금액이 없다. 재생해도 없다 */
        NO_AMOUNT,
        /** PG 가 처리하지 않았고 우리는 읽기 타임아웃을 받는다 */
        TIMEOUT_UNPROCESSED,
        /** 서킷이 열려 보내지 않는다 */
        CIRCUIT_OPEN,
        /** PG 가 거절을 확정한다 */
        REJECT,
        /** 보낸 직후 우리 서버가 죽는다. PG 는 아무것도 하지 않는다 */
        DIE_UNPROCESSED,
        /** PG 가 처리한 직후 우리 서버가 죽는다 */
        DIE_PROCESSED
    }

    /** 요청 처리 중 서버가 죽은 것을 흉내 낸다. 애플리케이션이 잡지 않는 {@link Error} 다. */
    public static final class ServerDied extends Error {
    }

    public enum Lookup { NORMAL, NOT_FOUND, EMPTY, CIRCUIT_OPEN, UNSUPPORTED, BREAKER_OPEN,
        /** 처리한 취소가 조회에 아직 나타나지 않는다 */
        NOT_YET_VISIBLE }

    private static final class Account {
        long amount;
        final List<PgCancelEntry> cancels = new ArrayList<>();

        long balance() {
            return amount - cancels.stream().filter(c -> "DONE".equals(c.status()))
                    .mapToLong(PgCancelEntry::amount).sum();
        }
    }

    private final Map<String, Account> accounts = new HashMap<>();
    private final Map<String, Object> replies = new HashMap<>();
    private final Deque<Fault> faults = new ArrayDeque<>();
    private final List<PgCancelCommand> cancelCalls = new ArrayList<>();
    private volatile Lookup lookup = Lookup.NORMAL;
    private volatile Runnable beforeCancel;
    private volatile Runnable beforeLookup;
    private volatile Runnable afterCancel;
    private volatile UnaryOperator<String> reasonRewrite = UnaryOperator.identity();
    private final AtomicInteger lookupCalls = new AtomicInteger();

    public synchronized void reset() {
        accounts.clear();
        replies.clear();
        faults.clear();
        cancelCalls.clear();
        lookup = Lookup.NORMAL;
        beforeCancel = null;
        beforeLookup = null;
        afterCancel = null;
        reasonRewrite = UnaryOperator.identity();
        lookupCalls.set(0);
    }

    /** 시험 사이에 남으면 안 되는 주입만 푼다. 결제와 취소 내역은 둔다. */
    public synchronized void clearFaults() {
        faults.clear();
        lookup = Lookup.NORMAL;
        beforeCancel = null;
        beforeLookup = null;
        afterCancel = null;
        reasonRewrite = UnaryOperator.identity();
    }

    /** PG 가 처리한 뒤, 응답이 우리에게 오기 전에 한 번 실행한다. */
    public void afterNextCancel(Runnable hook) {
        this.afterCancel = hook;
    }

    /** 앞으로 PG 가 적는 취소 사유를 바꾼다. 표식이 조회에 그대로 보이지 않는 PG 를 흉내 낸다. */
    public void rewriteReasons(UnaryOperator<String> rewrite) {
        this.reasonRewrite = rewrite;
    }

    public int lookupCalls() {
        return lookupCalls.get();
    }

    /** 우리를 거치지 않은 취소(PG 관리자 화면 등). */
    public synchronized String externalCancel(String paymentKey, String reason, long amount) {
        Account account = accounts.get(paymentKey);
        String transactionKey = "ext-" + paymentKey + "-" + account.cancels.size();
        account.cancels.add(new PgCancelEntry(reason, amount, "DONE", AppClock.now(), transactionKey));
        return transactionKey;
    }

    /** 앞서 처리하지 않았던 요청이 PG 에 뒤늦게 반영된다. */
    public synchronized void arriveLate(PgCancelCommand command) {
        replies.computeIfAbsent(command.idempotencyKey(), key -> execute(command));
    }

    /** 이미 적힌 취소의 금액을 바꾼다. */
    public synchronized void changeAmounts(String paymentKey, long amount) {
        accounts.get(paymentKey).cancels.replaceAll(c -> new PgCancelEntry(c.reason(), amount, c.status(),
                c.canceledAt(), c.transactionKey()));
    }

    public synchronized void approved(String paymentKey, long amount) {
        Account account = new Account();
        account.amount = amount;
        accounts.put(paymentKey, account);
    }

    /** 이미 적힌 취소의 상태를 바꾼다. DONE 이 아닌 취소는 남은 금액에서 빠지지 않는다. */
    public synchronized void markCancels(String paymentKey, String status) {
        accounts.get(paymentKey).cancels.replaceAll(c -> new PgCancelEntry(c.reason(), c.amount(), status,
                c.canceledAt(), c.transactionKey()));
    }

    public synchronized void failNextCancel(Fault fault) {
        faults.add(fault);
    }

    public void lookup(Lookup mode) {
        this.lookup = mode;
    }

    /** 다음 취소 호출 한 번, PG 가 처리하기 전에 실행한다. */
    public void beforeNextCancel(Runnable hook) {
        this.beforeCancel = hook;
    }

    /** 다음 취소 조회 한 번, 답하기 전에 실행한다. */
    public void beforeNextLookup(Runnable hook) {
        this.beforeLookup = hook;
    }

    public synchronized long refunded(String paymentKey) {
        Account account = accounts.get(paymentKey);
        return account.amount - account.balance();
    }

    public synchronized List<PgCancelEntry> cancels(String paymentKey) {
        return List.copyOf(accounts.get(paymentKey).cancels);
    }

    public synchronized List<PgCancelCommand> cancelCalls() {
        return List.copyOf(cancelCalls);
    }

    @Override
    public PgCancelResult cancel(PgCancelCommand command) {
        Runnable hook = beforeCancel;
        beforeCancel = null;
        if (hook != null) {
            hook.run();
        }
        PgCancelResult result = process(command);
        Runnable after = afterCancel;
        afterCancel = null;
        if (after != null) {
            after.run();
        }
        return result;
    }

    private synchronized PgCancelResult process(PgCancelCommand command) {
        cancelCalls.add(command);
        Fault fault = faults.poll();
        if (fault == Fault.BEFORE_SEND) {
            throw new ResourceAccessException("connect", new ConnectException("refused"));
        }
        if (fault == Fault.TIMEOUT_UNPROCESSED) {
            throw new ResourceAccessException("read", new SocketTimeoutException("Read timed out"));
        }
        if (fault == Fault.CIRCUIT_OPEN) {
            throw CallNotPermittedException.createCallNotPermittedException(CircuitBreaker.ofDefaults("stub"));
        }
        if (fault == Fault.REJECT) {
            throw new PgCancelNotRetryableException("NOT_CANCELABLE_PAYMENT", "거절");
        }
        if (fault == Fault.DIE_UNPROCESSED) {
            throw new ServerDied();
        }
        Object reply = replies.computeIfAbsent(command.idempotencyKey(), key -> execute(command));
        if (fault == Fault.DIE_PROCESSED) {
            throw new ServerDied();
        }
        if (fault == Fault.LOSE_RESPONSE) {
            throw new ResourceAccessException("read", new SocketTimeoutException("Read timed out"));
        }
        if (reply instanceof RuntimeException error) {
            throw error;
        }
        if (fault == Fault.NO_AMOUNT) {
            PgCancelResult first = (PgCancelResult) reply;
            reply = new PgCancelResult(first.transactionKey(), null);
            replies.put(command.idempotencyKey(), reply);
        }
        return (PgCancelResult) reply;
    }

    private Object execute(PgCancelCommand command) {
        Account account = accounts.get(command.paymentKey());
        if (account == null) {
            return new PgCancelNotRetryableException("NOT_FOUND_PAYMENT", "없는 결제");
        }
        if (account.balance() == 0) {
            return new PgCancelResult("already-" + command.idempotencyKey(), null, true);   // 토스 어댑터와 같게
        }
        if (command.cancelAmount() > account.balance()) {
            return new PgCancelNotRetryableException("NOT_CANCELABLE_AMOUNT", "취소 할 수 없는 금액");
        }
        String transactionKey = "tx-" + command.idempotencyKey();
        account.cancels.add(new PgCancelEntry(reasonRewrite.apply(command.reason()), command.cancelAmount(), "DONE",
                AppClock.now(), transactionKey));
        return new PgCancelResult(transactionKey, command.cancelAmount());
    }

    @Override
    public PgCancelInquiry lookupCancellation(String paymentKey, String provider) {
        lookupCalls.incrementAndGet();
        Runnable hook = beforeLookup;
        beforeLookup = null;
        if (hook != null) {
            hook.run();
        }
        return switch (lookup) {
            case NOT_FOUND, EMPTY -> PgCancelInquiry.unknown();
            case CIRCUIT_OPEN -> throw new IllegalStateException("circuit open");
            case UNSUPPORTED -> PgCancelInquiry.cancelUnsupported();
            case BREAKER_OPEN -> throw CallNotPermittedException
                    .createCallNotPermittedException(CircuitBreaker.ofDefaults("stub-query"));
            case NOT_YET_VISIBLE -> beforeCancels(paymentKey);
            case NORMAL -> snapshot(paymentKey);
        };
    }

    private synchronized PgCancelInquiry beforeCancels(String paymentKey) {
        return PgCancelInquiry.found(accounts.get(paymentKey).amount, List.of());
    }

    private synchronized PgCancelInquiry snapshot(String paymentKey) {
        Account account = accounts.get(paymentKey);
        return account == null ? PgCancelInquiry.unknown() : PgCancelInquiry.found(account.balance(), account.cancels);
    }

    @Override
    public PgApproveResult approve(PgApproveCommand command) {
        approved(command.paymentKey(), command.amount());
        return PgApproveResult.success("CARD");
    }

    @Override
    public PgQueryResult query(String paymentKey) {
        return new PgQueryResult(PgPaymentStatus.APPROVED, "CARD");
    }
}
