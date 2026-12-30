package com.beomsu.becommerce.order.compensation;

import com.beomsu.becommerce.payment.PaymentException;
import com.beomsu.becommerce.payment.PaymentService;
import com.beomsu.becommerce.shared.DomainException;
import com.beomsu.becommerce.shared.Money;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.dao.CannotAcquireLockException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class CompensationAdminServiceTest {

    private CompensationTaskRepository repository;
    private CompensationExecutor executor;
    private CompensationAdminService service;

    @BeforeEach
    void setUp() {
        repository = mock(CompensationTaskRepository.class);
        executor = mock(CompensationExecutor.class);
        service = new CompensationAdminService(repository, executor);
    }

    /** maxRetries(5)만큼 실패시켜 FAILED로 소진된 태스크를 만든다. */
    private CompensationTask failedTask() {
        CompensationTask t = CompensationTask.networkCancel("ord-1", 14_000, "재고 부족: 자동 망취소");
        for (int i = 0; i < 5; i++) {
            t.recordFailure("일시 오류", Instant.now().plusSeconds(60));
        }
        return t;
    }

    /** 잠금 조회를 포함해 id 조회가 모두 같은 태스크를 돌려주게 한다. */
    private void found(long id, CompensationTask t) {
        when(repository.findById(id)).thenReturn(Optional.of(t));
        when(repository.findByIdForUpdate(id)).thenReturn(Optional.of(t));
        when(repository.findByIdSkipLocked(id)).thenReturn(Optional.of(t));
    }

    @Test
    @DisplayName("list(FAILED): 상태별 태스크 페이지를 뷰로 매핑한다")
    void listMapsToView() {
        CompensationTask t = failedTask();
        Pageable pageable = PageRequest.of(0, 20);
        when(repository.findByStatus(eq(CompensationStatus.FAILED), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(t), pageable, 1));

        Page<CompensationTaskView> views = service.list(CompensationStatus.FAILED, pageable);

        assertThat(views).hasSize(1);
        CompensationTaskView v = views.getContent().get(0);
        assertThat(v.orderNo()).isEqualTo("ord-1");
        assertThat(v.amount()).isEqualTo(14_000);
        assertThat(v.status()).isEqualTo(CompensationStatus.FAILED);
        assertThat(v.retryCount()).isEqualTo(5);
        assertThat(v.lastError()).isEqualTo("일시 오류");
    }

    @Test
    @DisplayName("retry 성공: reopen(PENDING·retryCount 0) 저장 후 attemptWaiting이 태스크를 DONE 으로 만들면 true")
    void retrySucceeds() {
        CompensationTask t = failedTask();
        found(7L, t);
        doAnswer(invocation -> {
            t.reopen();
            return null;
        }).when(executor).reopen(7L);
        doAnswer(invocation -> {
            // 재무장이 저장된 상태(PENDING·retryCount 0)에서 시도한다.
            assertThat(t.getStatus()).isEqualTo(CompensationStatus.PENDING);
            assertThat(t.getRetryCount()).isZero();
            t.markDone();
            return null;
        }).when(executor).attemptWaiting(7L);

        boolean ok = service.retry(7L);

        assertThat(ok).isTrue();
        // 재무장(행 잠금 아래 전이)이 끝났고, 즉시 시도가 호출됐다.
        verify(executor).reopen(7L);
        verify(executor).attemptWaiting(7L);
        verify(executor, never()).recordFailure(anyLong(), anyString());
    }

    @Test
    @DisplayName("retry 재실패: attemptWaiting이 예외를 던지면 recordFailure로 흡수하고 false")
    void retryStillFailsRecordsFailure() {
        CompensationTask t = failedTask();
        found(7L, t);
        doThrow(new RuntimeException("여전히 PG 장애")).when(executor).attemptWaiting(7L);

        boolean ok = service.retry(7L);

        assertThat(ok).isFalse();
        verify(executor).reopen(7L);
        verify(executor).attemptWaiting(7L);
        verify(executor).recordFailure(eq(7L), anyString());
    }

    /** 실제 실행기를 붙인다. 실행기가 안에서 처리하는 실패는 예외로 올라오지 않는다. */
    private boolean retryWithRealExecutor(CompensationTask task, PaymentException failure) {
        PaymentService paymentService = mock(PaymentService.class);
        if (failure != null) {
            doThrow(failure).when(paymentService).cancelByOrderNo(anyString(), any(Money.class), anyString());
        }
        found(7L, task);
        CompensationExecutor real = new CompensationExecutor(repository, paymentService, new SimpleMeterRegistry());
        return new CompensationAdminService(repository, real).retry(7L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CANCEL_CIRCUIT_OPEN", "CANCEL_CONNECT_FAILED", "CANCEL_OUTCOME_UNKNOWN",
            "CANCEL_NOT_RETRYABLE", "PAYMENT_UNRESOLVED", "PAYMENT_NOT_FOUND"})
    @DisplayName("retry: 실행기가 예외 없이 처리해도 환불이 끝나지 않았으면 false")
    void retryNotDoneIsFalse(String code) {
        CompensationTask t = failedTask();

        boolean ok = retryWithRealExecutor(t, new PaymentException(code, code));

        assertThat(ok).isFalse();
        assertThat(t.getStatus()).isNotEqualTo(CompensationStatus.DONE);
    }

    @Test
    @DisplayName("retry: 실제 실행기가 취소에 성공하면 true")
    void retryDoneIsTrue() {
        CompensationTask t = failedTask();

        assertThat(retryWithRealExecutor(t, null)).isTrue();
        assertThat(t.getStatus()).isEqualTo(CompensationStatus.DONE);
    }

    @ParameterizedTest
    @EnumSource(value = CompensationStatus.class, names = "FAILED", mode = EnumSource.Mode.EXCLUDE)
    @DisplayName("retry: FAILED 가 아니면 409 코드로 거절하고 환불을 다시 보내지 않는다(#566)")
    void retryRejectsNonFailed(CompensationStatus status) {
        CompensationTask t = CompensationTask.networkCancel("ord-1", 4_000, "부분 취소");
        if (status == CompensationStatus.DONE) {
            t.markDone();
        }
        assertThat(t.getStatus()).isEqualTo(status);
        PaymentService paymentService = mock(PaymentService.class);
        found(7L, t);
        CompensationExecutor real = new CompensationExecutor(repository, paymentService, new SimpleMeterRegistry());

        assertThatThrownBy(() -> new CompensationAdminService(repository, real).retry(7L))
                .isInstanceOfSatisfying(DomainException.class,
                        e -> assertThat(e.code()).isEqualTo("INVALID_STATE_TRANSITION"));

        verifyNoInteractions(paymentService);
        assertThat(t.getStatus()).isEqualTo(status);
    }

    @Test
    @DisplayName("retry: 잠금 전에 본 상태가 FAILED 여도 잠근 뒤 아니면 거절한다(동시 재시도)")
    void retryRechecksUnderLock() {
        CompensationTask before = failedTask();
        CompensationTask locked = CompensationTask.networkCancel("ord-1", 4_000, "부분 취소");   // 그사이 PENDING
        PaymentService paymentService = mock(PaymentService.class);
        when(repository.findById(7L)).thenReturn(Optional.of(before));
        when(repository.findByIdForUpdate(7L)).thenReturn(Optional.of(locked));
        CompensationExecutor real = new CompensationExecutor(repository, paymentService, new SimpleMeterRegistry());

        assertThatThrownBy(() -> new CompensationAdminService(repository, real).retry(7L))
                .isInstanceOfSatisfying(DomainException.class,
                        e -> assertThat(e.code()).isEqualTo("INVALID_STATE_TRANSITION"));

        verifyNoInteractions(paymentService);
    }

    @Test
    @DisplayName("retry: 재무장이 행 잠금을 못 얻으면 500 이 아니라 409 코드로 거절한다(#572)")
    void retryLockTimeoutIsConflict() {
        found(7L, failedTask());
        doThrow(new CannotAcquireLockException("Lock wait timeout exceeded")).when(executor).reopen(7L);

        assertThatThrownBy(() -> service.retry(7L))
                .isInstanceOfSatisfying(DomainException.class,
                        e -> assertThat(e.code()).isEqualTo("INVALID_STATE_TRANSITION"));

        verify(executor, never()).attemptWaiting(anyLong());
    }

    @Test
    @DisplayName("retry: 없는 id는 404 코드로 거절하고 아무 것도 하지 않는다")
    void retryUnknownIdIsNotFound() {
        when(repository.findById(99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.retry(99L))
                .isInstanceOfSatisfying(DomainException.class,
                        e -> assertThat(e.code()).isEqualTo("COMPENSATION_NOT_FOUND"));

        verify(executor, never()).reopen(anyLong());
        verify(executor, never()).attemptWaiting(anyLong());
        verify(executor, never()).recordFailure(anyLong(), anyString());
    }
}
