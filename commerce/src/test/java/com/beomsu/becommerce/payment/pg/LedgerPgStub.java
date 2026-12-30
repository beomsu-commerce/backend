package com.beomsu.becommerce.payment.pg;

import com.beomsu.becommerce.shared.AppClock;
import org.springframework.web.client.ResourceAccessException;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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
        NO_AMOUNT
    }

    public enum Lookup { NORMAL, NOT_FOUND, EMPTY, CIRCUIT_OPEN, UNSUPPORTED }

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

    public synchronized void reset() {
        accounts.clear();
        replies.clear();
        faults.clear();
        cancelCalls.clear();
        lookup = Lookup.NORMAL;
        beforeCancel = null;
        beforeLookup = null;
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
        return process(command);
    }

    private synchronized PgCancelResult process(PgCancelCommand command) {
        cancelCalls.add(command);
        Fault fault = faults.poll();
        if (fault == Fault.BEFORE_SEND) {
            throw new ResourceAccessException("connect", new ConnectException("refused"));
        }
        Object reply = replies.computeIfAbsent(command.idempotencyKey(), key -> execute(command));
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
        account.cancels.add(new PgCancelEntry(command.reason(), command.cancelAmount(), "DONE",
                AppClock.now(), transactionKey));
        return new PgCancelResult(transactionKey, command.cancelAmount());
    }

    @Override
    public PgCancelInquiry lookupCancellation(String paymentKey, String provider) {
        Runnable hook = beforeLookup;
        beforeLookup = null;
        if (hook != null) {
            hook.run();
        }
        return switch (lookup) {
            case NOT_FOUND, EMPTY -> PgCancelInquiry.unknown();
            case CIRCUIT_OPEN -> throw new IllegalStateException("circuit open");
            case UNSUPPORTED -> PgCancelInquiry.cancelUnsupported();
            case NORMAL -> snapshot(paymentKey);
        };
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
