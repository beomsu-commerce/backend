package com.beomsu.becommerce.shared;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * DB 교착으로 롤백된 작업을 짧게 쉬고 다시 한다.
 *
 * <p><b>트랜잭션 하나인 작업만 넘긴다.</b> 교착은 그 트랜잭션이 모두 롤백된 실패다. 앞에서 커밋한 트랜잭션이나
 * 외부 호출이 있는 작업을 통째로 다시 하면 그 앞부분이 한 번 더 일어난다(#597: 취소가 두 번 환불됨).
 *
 * <p>이미 트랜잭션 안이면 다시 하지 않는다. 교착이 바깥 트랜잭션까지 롤백시켜, 안쪽만 다시 해도 커밋되지 않는다.
 */
public final class DeadlockRetry {

    public static final int MAX_ATTEMPTS = 3;

    private static final Logger log = LoggerFactory.getLogger(DeadlockRetry.class);

    private DeadlockRetry() {
    }

    /** @param onRetry 다시 하기 직전마다 부른다(지표용) */
    public static <T> T run(Supplier<T> work, Runnable onRetry) {
        return run(work, e -> e instanceof CannotAcquireLockException, onRetry);
    }

    /**
     * 다시 할 실패를 부르는 쪽이 고른다. 기본({@link #run(Supplier, Runnable)})은 교착만이다. 기본을 넓히면 트랜잭션이
     * 여럿인 결제 확정까지 통째로 다시 돈다. 롤백이 확정된 실패만 고른다.
     */
    public static <T> T run(Supplier<T> work, Predicate<RuntimeException> retryable, Runnable onRetry) {
        for (int attempt = 1; ; attempt++) {
            try {
                return work.get();
            } catch (RuntimeException e) {
                if (!retryable.test(e) || attempt >= MAX_ATTEMPTS
                        || TransactionSynchronizationManager.isActualTransactionActive()) {
                    throw e;
                }
                log.info("잠금 실패나 충돌로 롤백된 작업을 다시 함 attempt={} : {}", attempt, e.getMessage());
                onRetry.run();
                sleepBriefly(attempt, e);
            }
        }
    }

    /** (20~50ms) × 시도 횟수. 인터럽트되면 표시를 되돌리고 원래 예외를 던진다. */
    private static void sleepBriefly(int attempt, RuntimeException cause) {
        try {
            Thread.sleep((long) ThreadLocalRandom.current().nextInt(20, 51) * attempt);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw cause;
        }
    }
}
