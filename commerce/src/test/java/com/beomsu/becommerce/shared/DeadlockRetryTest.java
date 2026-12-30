package com.beomsu.becommerce.shared;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DeadlockRetryTest {

    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicInteger retries = new AtomicInteger();

    private String failing(int times) {
        return DeadlockRetry.run(() -> {
            if (calls.incrementAndGet() <= times) {
                throw new CannotAcquireLockException("Deadlock found when trying to get lock");
            }
            return "ok";
        }, retries::incrementAndGet);
    }

    @Test
    @DisplayName("교착이 두 번 나도 세 번째에 끝낸다")
    void retriesUpToLimit() {
        assertThat(failing(2)).isEqualTo("ok");
        assertThat(calls).hasValue(3);
        assertThat(retries).hasValue(2);
    }

    @Test
    @DisplayName("세 번 모두 교착이면 던진다")
    void givesUp() {
        assertThatThrownBy(() -> failing(3)).isInstanceOf(CannotAcquireLockException.class);
        assertThat(calls).hasValue(3);
        assertThat(retries).hasValue(2);
    }

    @Test
    @DisplayName("기본 범위는 잠금 대기 초과를 다시 하지 않는다")
    void defaultDoesNotRetryLockWaitTimeout() {
        AtomicInteger attempts = new AtomicInteger();

        assertThatThrownBy(() -> DeadlockRetry.run(() -> {
            attempts.incrementAndGet();
            throw new PessimisticLockingFailureException("1205");
        }, retries::incrementAndGet)).isInstanceOf(PessimisticLockingFailureException.class);

        assertThat(attempts).hasValue(1);
        assertThat(retries).hasValue(0);
    }

    @Test
    @DisplayName("부르는 쪽이 고른 실패는 다시 하고, 고르지 않은 실패는 던진다")
    void retriesWhatTheCallerChose() {
        AtomicInteger attempts = new AtomicInteger();

        assertThat(DeadlockRetry.run(() -> {
            if (attempts.incrementAndGet() == 1) {
                throw new PessimisticLockingFailureException("1205");
            }
            return "ok";
        }, e -> e instanceof PessimisticLockingFailureException, retries::incrementAndGet)).isEqualTo("ok");
        assertThatThrownBy(() -> DeadlockRetry.run(() -> {
            throw new IllegalStateException("다른 실패");
        }, e -> e instanceof PessimisticLockingFailureException, retries::incrementAndGet))
                .isInstanceOf(IllegalStateException.class);

        assertThat(retries).hasValue(1);
    }

    @Test
    @DisplayName("트랜잭션 안에서는 다시 하지 않는다. 바깥이 이미 롤백돼 커밋되지 않는다")
    void doesNotRetryInsideTransaction() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThatThrownBy(() -> failing(1)).isInstanceOf(CannotAcquireLockException.class);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
        assertThat(calls).hasValue(1);
        assertThat(retries).hasValue(0);
    }
}
